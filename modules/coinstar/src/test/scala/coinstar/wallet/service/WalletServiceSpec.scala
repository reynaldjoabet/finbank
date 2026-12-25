package coinstar.wallet.service

import java.util.UUID

import coinstar.wallet.domain.*
import coinstar.wallet.persistence.*
import coinstar.wallet.TestDatabase
import io.getquill.jdbczio.Quill
import io.getquill.SnakeCase
import zio.*
import zio.test.*
import javax.sql.DataSource

object WalletServiceSpec extends ZIOSpecDefault {

  private type Env = DataSource & WalletService & IdempotencyService

  private val env: ZLayer[Any, Throwable, Env] =
    ZLayer.make[Env](
      TestDatabase.dataSource,
      Quill.Postgres.fromNamingStrategy(SnakeCase),
      WalletRepoLive.layer,
      LedgerRepoLive.layer,
      VoucherRepoLive.layer,
      IdempotencyRepoLive.layer,
      WalletServiceLive.layer,
      IdempotencyServiceLive.layer
    )

  private def execute(statement: String): ZIO[DataSource, Throwable, Unit] =
    ZIO.serviceWithZIO[DataSource](ds =>
      ZIO.attemptBlocking {
        scala.util.Using.resource(ds.getConnection) { connection =>
          val _ = connection.createStatement().execute(statement)
        }
      }
    )

  private def count(table: String): ZIO[DataSource, Throwable, Long] =
    ZIO.serviceWithZIO[DataSource](ds =>
      ZIO.attemptBlocking {
        scala.util.Using.resource(ds.getConnection) { connection =>
          val rows = connection.createStatement().executeQuery(s"SELECT count(*) FROM $table")
          val _    = rows.next()
          rows.getLong(1)
        }
      }
    )

  private def voucher(
      code: String,
      amount: Long,
      asset: String = "USD",
      expires: String = "1 day"
  ) =
    execute(
      s"INSERT INTO kiosk_vouchers (code, asset, amount_minor, expires_at) VALUES ('$code', '$asset', $amount, now() + interval '$expires')"
    )

  override def spec: Spec[Any, Any] =
    suite("WalletService on PostgreSQL")(
      test("concurrent requests for the same wallet create one") {
        val user = UserId.random
        for {
          wallets <- ZIO.foreachPar(1 to 8)(_ => WalletService.createWallet(user, Asset.USD))
          rows    <- count("wallets")
        } yield assertTrue(wallets.map(_.id.value).distinct.size == 1, rows == 1L)
      },
      test("a voucher is paid out once, also when redeemed several times at once") {
        val user = UserId.random
        for {
          wallet  <- WalletService.createWallet(user, Asset.USD)
          _       <- voucher("V1", 500)
          results <-
            ZIO.foreachPar(1 to 8)(_ => WalletService.redeemVoucher(user, wallet.id, "V1").either)
          after   <- WalletService.getWallet(user, wallet.id)
          txs     <- count("ledger_txs")
          entries <- count("ledger_entries")
        } yield assertTrue(
          results.count(_.isRight) == 1,
          results
            .collect { case Left(e) => e }
            .forall(_ == DomainError.Conflict("Voucher already redeemed")),
          after.balanceMinor == 500L,
          txs == 1L,
          entries == 1L
        )
      },
      test("different vouchers redeemed at once are all credited") {
        val user = UserId.random
        for {
          wallet <- WalletService.createWallet(user, Asset.USD)
          _      <- ZIO.foreachDiscard(1 to 10)(i => voucher(s"V$i", 100))
          _      <- ZIO.foreachParDiscard(1 to 10)(i =>
                 WalletService.redeemVoucher(user, wallet.id, s"V$i")
               )
          after <- WalletService.getWallet(user, wallet.id)
        } yield assertTrue(after.balanceMinor == 1000L)
      },
      test("a failure after the voucher was marked undoes everything") {
        val user = UserId.random
        for {
          wallet <- WalletService.createWallet(user, Asset.USD)
          _      <- voucher("V1", 500)
          _      <- execute(s"UPDATE wallets SET balance_minor = ${Long.MaxValue}")
          error  <- WalletService.redeemVoucher(user, wallet.id, "V1").flip
          _      <- execute("UPDATE wallets SET balance_minor = 0")
          txs    <- count("ledger_txs")
          _      <- WalletService.redeemVoucher(user, wallet.id, "V1")
          after  <- WalletService.getWallet(user, wallet.id)
        } yield assertTrue(
          error.isInstanceOf[DomainError.External],
          txs == 0L,
          after.balanceMinor == 500L
        )
      },
      test("an expired voucher, one for another asset and another user's wallet are refused") {
        val user = UserId.random
        for {
          wallet  <- WalletService.createWallet(user, Asset.USD)
          _       <- voucher("OLD", 500, expires = "-1 day")
          _       <- voucher("BTC", 500, asset = "BTC")
          _       <- voucher("OK", 500)
          expired <- WalletService.redeemVoucher(user, wallet.id, "OLD").flip
          asset   <- WalletService.redeemVoucher(user, wallet.id, "BTC").flip
          other   <- WalletService.redeemVoucher(UserId.random, wallet.id, "OK").flip
        } yield assertTrue(
          expired == DomainError.Validation("Voucher expired"),
          asset == DomainError.Validation("Voucher asset does not match wallet asset"),
          other == DomainError.NotFound("Wallet not found")
        )
      },
      test("an idempotency key runs the work once and gives every caller the same answer") {
        val user = UserId.random
        for {
          wallet <- WalletService.createWallet(user, Asset.USD)
          _      <- voucher("V1", 500)
          redeem  = WalletService.redeemVoucher(user, wallet.id, "V1")
          ids    <- ZIO.foreachPar(1 to 8)(_ => IdempotencyService.run(user, "k", "hash")(redeem))
          reuse  <- IdempotencyService.run(user, "k", "other")(redeem).flip
          after  <- WalletService.getWallet(user, wallet.id)
        } yield assertTrue(
          ids.map(_.value).distinct.size == 1,
          reuse == DomainError.Conflict("Idempotency-Key reuse with different payload"),
          after.balanceMinor == 500L
        )
      },
      test("failed work gives the idempotency key back") {
        val user = UserId.random
        for {
          wallet <- WalletService.createWallet(user, Asset.USD)
          redeem  = WalletService.redeemVoucher(user, wallet.id, "V1")
          error  <- IdempotencyService.run(user, "k", "hash")(redeem).flip
          _      <- voucher("V1", 500)
          _      <- IdempotencyService.run(user, "k", "hash")(redeem)
          after  <- WalletService.getWallet(user, wallet.id)
        } yield assertTrue(
          error == DomainError.NotFound("Voucher not found"),
          after.balanceMinor == 500L
        )
      }
    ).provide(env) @@ TestAspect.withLiveClock @@ TestAspect.parallelN(3) @@
      TestAspect.timeout(2.minutes)

}
