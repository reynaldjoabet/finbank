package migrantbank.service

import java.util.UUID

import com.augustnagro.magnum.{Spec as _, *}
import migrantbank.config.AppConfig
import migrantbank.db.Db
import migrantbank.domain.{*, given}
import migrantbank.ratelimit.RateLimiter
import migrantbank.repo.*
import migrantbank.security.{JwtService, PasswordHasher, TokenHash}
import migrantbank.TestDatabase
import zio.*
import zio.test.*

object MoneyMovementSpec extends ZIOSpecDefault {

  private given CanEqual[AppError, AppError]                             = CanEqual.derived
  private given CanEqual[AdminService.Analytics, AdminService.Analytics] = CanEqual.derived

  private type Env = Db & TransferService & FundingService & LoanService & FamilyService &
    AuthService & SupportService & PaycheckService & AdminService

  private val config: ZLayer[Any, Throwable, AppConfig] =
    ZLayer.scoped {
      TestDatabase.fresh.map { (url, user, password) =>
        AppConfig(
          AppConfig.Http("localhost", 0),
          AppConfig.Db(url, user, password, maxPoolSize = 8),
          AppConfig.Security("", 5, AppConfig.Jwt("test", "a-secret-for-tests-only", 15, 30)),
          AppConfig.Fraud(flagThresholdMinor = 1000000),
          AppConfig.RateLimit(1000, 1000),
          AppConfig.Monitoring(60, "", "")
        )
      }
    }

  private val env: ZLayer[Any, Throwable, Env] =
    ZLayer.make[Env](
      config,
      Db.live,
      PasswordHasher.live,
      JwtService.live,
      RateLimiter.live,
      TransferService.live,
      FundingService.live,
      LoanService.live,
      FamilyService.live,
      AuthService.live,
      SupportService.live,
      PaycheckService.live,
      AdminService.live
    )

  private def usd(minor: Long): Money = Money(minor, "USD")

  private def inDb[A](f: DbTx ?=> A): ZIO[Db, AppError, A] =
    ZIO.serviceWithZIO[Db](_.transaction(f))

  private def newUser(balance: Long): ZIO[Db & FundingService, AppError, UUID] =
    for {
      id     <- ZIO.succeed(UUID.randomUUID())
      profile = UserProfile("Ada", "L", "1990-01-01", id.toString, "Street 1", "123456789")
      _      <- inDb {
             UserRepo.insert(id, profile, "enc", "6789", KycStatus.VERIFIED)
             val _ = AccountRepo.ensureUserAccount(id, "USD")
           }
      _ <- ZIO.when(balance > 0)(
             ZIO.serviceWithZIO[FundingService](_.topUp(id, usd(balance), "card", "c"))
           )
    } yield id

  private def balance(userId: UUID): ZIO[Db, AppError, Long] =
    inDb(AccountRepo.getUserAccount(userId).map(_.balanceMinor).getOrElse(-1L))

  private def transfers = ZIO.service[TransferService]

  /**
    * The money in all accounts, compared with what the ledger says, account by account. The loan
    * fund starts with a balance that has no ledger entry.
    */
  private val accountsOffLedger: ZIO[Db, AppError, Long] =
    inDb {
      sql"""SELECT count(*) FROM accounts a
            WHERE a.balance_minor - (CASE WHEN a.id = ${SystemAccounts.LoanFund} THEN 100000000000 ELSE 0 END)
              <> (SELECT COALESCE(sum(amount_minor), 0) FROM ledger_entries WHERE account_id = a.id)"""
        .query[Long]
        .run()
        .head
    }

  override def spec: Spec[Any, Any] =
    suite("Money movement on PostgreSQL")(
      test("concurrent transfers never lose a change or overdraw the sender") {
        for {
          a       <- newUser(1000)
          b       <- newUser(0)
          service <- transfers
          results <-
            ZIO.foreachPar(1 to 20)(_ => service.p2p(a, b, usd(100), None, None, "c").either)
          left <- balance(a)
          got  <- balance(b)
          off  <- accountsOffLedger
        } yield assertTrue(
          results.count(_.isRight) == 10,
          results
            .collect { case Left(e) => e }
            .forall(_ == AppError.Validation("Insufficient funds")),
          left == 0L,
          got == 1000L,
          off == 0L
        )
      },
      test("transfers in both directions at once don't deadlock") {
        for {
          a       <- newUser(5000)
          b       <- newUser(5000)
          service <- transfers
          results <- ZIO.foreachPar(1 to 40) { i =>
                       val (from, to) = if (i % 2 == 0) (a, b) else (b, a)
                       service.p2p(from, to, usd(10), None, None, "c").either
                     }
          left <- balance(a)
          got  <- balance(b)
        } yield assertTrue(results.forall(_.isRight), left == 5000L, got == 5000L)
      },
      test("the same idempotency key moves the money once, also when sent at once") {
        for {
          a       <- newUser(1000)
          b       <- newUser(0)
          service <- transfers
          results <-
            ZIO.foreachPar(1 to 10)(_ => service.p2p(a, b, usd(100), None, Some("k"), "c"))
          got  <- balance(b)
          list <- service.list(a)
        } yield assertTrue(
          results.map(_.id).distinct.size == 1,
          got == 100L,
          list.count(_.transferType == TransferType.P2P) == 1
        )
      },
      test("an idempotency key is refused for a different amount") {
        for {
          a       <- newUser(1000)
          b       <- newUser(0)
          service <- transfers
          _       <- service.p2p(a, b, usd(100), None, Some("k"), "c")
          error   <- service.p2p(a, b, usd(200), None, Some("k"), "c").flip
          got     <- balance(b)
        } yield assertTrue(error.isInstanceOf[AppError.Conflict], got == 100L)
      },
      test("a failed ACH transfer is refunded once, also when several admins fail it at once") {
        for {
          a        <- newUser(1000)
          service  <- transfers
          transfer <- service.ach(a, "bank-1", usd(400), None, None, "c")
          during   <- balance(a)
          results  <- ZIO.foreachPar(1 to 8)(_ =>
                       service.adminSetStatus(transfer.id, TransferStatus.FAILED, "c").either
                     )
          after <- balance(a)
          error <- service.adminSetStatus(transfer.id, TransferStatus.COMPLETED, "c").flip
          off   <- accountsOffLedger
        } yield assertTrue(
          during == 600L,
          results.forall(_.isRight),
          after == 1000L,
          error.isInstanceOf[AppError.Conflict],
          off == 0L
        )
      },
      test("concurrent top-ups all count") {
        for {
          a       <- newUser(0)
          funding <- ZIO.service[FundingService]
          _       <- ZIO.foreachParDiscard(1 to 20)(_ => funding.topUp(a, usd(50), "card", "c"))
          got     <- balance(a)
          off     <- accountsOffLedger
        } yield assertTrue(got == 1000L, off == 0L)
      },
      test("a loan is stored and paid out") {
        for {
          a     <- newUser(10000)
          loans <- ZIO.service[LoanService]
          loan  <- loans.request(a, usd(3000), "c")
          error <- loans.request(a, usd(3001), "c").flip
          list  <- loans.list(a)
          got   <- balance(a)
          off   <- accountsOffLedger
        } yield assertTrue(
          list.map(_.id) == List(loan.id),
          list.map(_.dueDateIso) == List(loan.dueDateIso),
          loan.feeMinor == 90L,
          error.isInstanceOf[AppError.Validation],
          got == 13000L,
          off == 0L
        )
      },
      test("a family payout happens for all members or for none") {
        for {
          owner  <- newUser(1000)
          b      <- newUser(0)
          c      <- newUser(0)
          family <- ZIO.service[FamilyService]
          group  <- family.create(owner, Set(b, c), "c")
          listed <- family.list(owner)
          error  <- family.distribute(owner, group.id, Map(b -> usd(600), c -> usd(600)), "c").flip
          none   <- balance(b).zip(balance(c)).zip(balance(owner))
          _      <- family.distribute(owner, group.id, Map(b -> usd(600), c -> usd(300)), "c")
          paid   <- balance(b).zip(balance(c)).zip(balance(owner))
          off    <- accountsOffLedger
        } yield assertTrue(
          listed.map(_.memberUserIds) == List(Set(b, c)),
          error == AppError.Validation("Insufficient funds"),
          none == (0L, 0L, 1000L),
          paid == (600L, 300L, 100L),
          off == 0L
        )
      },
      test("a refresh token works once, also when it is sent several times at once") {
        for {
          a    <- newUser(0)
          auth <- ZIO.service[AuthService]
          now  <- Clock.instant
          _    <- inDb(
                 RefreshTokenRepo
                   .insert(UUID.randomUUID(), a, TokenHash.sha256Hex("raw"), now.plusSeconds(60))
               )
          results <- ZIO.foreachPar(1 to 8)(_ => auth.refresh(a, "raw", "c").either)
          expired <- auth.refresh(a, "other", "c").flip
          unknown <- auth.refresh(UUID.randomUUID(), "raw", "c").flip
        } yield assertTrue(
          results.count(_.isRight) == 1,
          expired == AppError.Unauthorized("Invalid refresh token"),
          unknown == AppError.Unauthorized("Invalid refresh token")
        )
      },
      test("an SMS code works once and not after it expired") {
        for {
          a       <- newUser(0)
          now     <- Clock.instant
          _       <- inDb(SmsCodeRepo.upsert(a, "123456", now.plusSeconds(60)))
          wrong   <- inDb(SmsCodeRepo.consume(a, "654321", now))
          late    <- inDb(SmsCodeRepo.consume(a, "123456", now.plusSeconds(61)))
          results <- ZIO.foreachPar(1 to 8)(_ => inDb(SmsCodeRepo.consume(a, "123456", now)))
        } yield assertTrue(!wrong, !late, results.count(identity) == 1)
      },
      test("tickets, enrollments, audit events and analytics are stored and read back") {
        for {
          a         <- newUser(500)
          support   <- ZIO.service[SupportService]
          paychecks <- ZIO.service[PaycheckService]
          admin     <- ZIO.service[AdminService]
          ticket    <- support.create(a, "help", "c")
          tickets   <- support.list(a)
          _         <- paychecks.enroll(a, "First", "c")
          _         <- paychecks.enroll(a, "Second", "c")
          enrolled  <- paychecks.get(a)
          audit     <- admin.audit(10)
          numbers   <- admin.analytics()
          missing   <- admin.setKyc(UUID.randomUUID(), KycStatus.VERIFIED, "c").flip
        } yield assertTrue(
          tickets.map(_.id) == List(ticket.id),
          enrolled.map(_.employerName) == Some("Second"),
          audit.map(_.kind).take(2) == List("paycheck_enrolled", "paycheck_enrolled"),
          numbers == AdminService.Analytics(1, 1, 500, 0, 1),
          missing.isInstanceOf[AppError.NotFound]
        )
      }
    ).provide(env) @@ TestAspect.withLiveClock @@ TestAspect.parallelN(3) @@
      TestAspect.timeout(2.minutes)

}
