package migrantbank.service

import java.util.UUID

import com.augustnagro.magnum.DbCon
import migrantbank.db.Db
import migrantbank.domain.{*, given}
import migrantbank.repo.*
import zio.*

trait LoanService {

  def quote(userId: UUID): IO[AppError, Money]

  def request(
      userId: UUID,
      amount: Money,
      correlationId: String
  ): IO[AppError, Loan]

  def list(userId: UUID): IO[AppError, List[Loan]]

}

object LoanService {

  val live: ZLayer[Db, Nothing, LoanService] =
    ZLayer.fromFunction { (db: Db) =>
      new LoanService {

        private val CapMinor = 200000L // $2,000 demo cap

        /**
          * 30% of what the user has sent, up to the cap.
          */
        private def eligible(userId: UUID)(using DbCon): Money =
          // Limited before multiplying, so that a large volume can't overflow.
          Money(
            (math.min(TransferRepo.sumOutgoingVolume(userId), CapMinor * 10) * 3 / 10)
              .min(CapMinor),
            "USD"
          )

        override def quote(userId: UUID): IO[AppError, Money] =
          db.query(eligible(userId))

        override def request(
            userId: UUID,
            amount: Money,
            correlationId: String
        ): IO[AppError, Loan] =
          if amount.amountMinor <= 0 then ZIO.fail(AppError.Validation("Amount must be > 0"))
          else
            for {
              now   <- Clock.instant
              today <- Clock.localDateTime.map(_.toLocalDate)
              due    = today.plusDays(30).toString
              id    <- Random.nextUUID
              loan  <- db.transaction {
                        val accounts = AccountRepo.lock(Set(userId), Set(SystemAccounts.LoanFund))
                        val userAcc  = accounts
                          .find(_.userId.contains(userId))
                          .getOrElse(throw AppError.NotFound("Account not found"))
                        val fundAcc = accounts
                          .find(_.id == SystemAccounts.LoanFund)
                          .getOrElse(throw AppError.NotFound("Loan fund account not found"))

                        val max = eligible(userId)
                        if (max.currency != amount.currency)
                          throw AppError.Validation("Currency mismatch")
                        if (amount.amountMinor > max.amountMinor)
                          throw AppError.Validation(
                            s"Amount exceeds eligible max: ${max.amountMinor}"
                          )

                        // 3%, at least one minor unit. The cap keeps the product small.
                        val fee  = math.max(1L, amount.amountMinor * 3 / 100)
                        val loan =
                          Loan(id, userId, amount, fee, due, LoanStatus.ACTIVE, now)

                        LoanRepo.insert(loan)
                        LedgerRepo.move(
                          fundAcc,
                          userAcc,
                          amount,
                          LedgerEntryType.LOAN,
                          loanId = Some(loan.id),
                          insufficient = "Loan fund depleted"
                        )
                        AuditRepo.append(
                          "loan_issued",
                          Some(userId),
                          correlationId,
                          s"principal=${amount.amountMinor} fee=$fee due=$due"
                        )
                        loan
                      }
            } yield loan

        override def list(userId: UUID): IO[AppError, List[Loan]] =
          db.query {
            LoanRepo.listByUser(userId)
          }
      }
    }

}
