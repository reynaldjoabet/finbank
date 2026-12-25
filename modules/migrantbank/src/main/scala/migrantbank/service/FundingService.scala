package migrantbank.service

import java.util.UUID

import migrantbank.db.Db
import migrantbank.domain.{*, given}
import migrantbank.repo.*
import zio.*

trait FundingService {

  def topUp(
      userId: UUID,
      amount: Money,
      source: String,
      correlationId: String
  ): IO[AppError, Account]

  def cashDeposit(
      userId: UUID,
      amount: Money,
      branchRef: String,
      correlationId: String
  ): IO[AppError, Account]

}

object FundingService {

  val live: ZLayer[Db, Nothing, FundingService] =
    ZLayer.fromFunction { (db: Db) =>
      new FundingService {

        override def topUp(
            userId: UUID,
            amount: Money,
            source: String,
            correlationId: String
        ): IO[AppError, Account] =
          if source.trim.isEmpty then ZIO.fail(AppError.Validation("Source required"))
          else
            fund(
              userId,
              amount,
              clearing = SystemAccounts.TopupClearing,
              entryType = LedgerEntryType.TOPUP,
              destination = s"TOPUP:$source",
              note = "Top-up",
              auditKind = "funding_topup",
              auditDetails = s"source=$source",
              correlationId
            )

        override def cashDeposit(
            userId: UUID,
            amount: Money,
            branchRef: String,
            correlationId: String
        ): IO[AppError, Account] =
          if branchRef.trim.isEmpty then ZIO.fail(
            AppError.Validation("Branch reference required")
          )
          else
            fund(
              userId,
              amount,
              clearing = SystemAccounts.CashClearing,
              entryType = LedgerEntryType.CASH_DEPOSIT,
              destination = s"CASH_DEPOSIT:$branchRef",
              note = "Cash deposit",
              auditKind = "funding_cash_deposit",
              auditDetails = s"branchRef=$branchRef",
              correlationId
            )

        private def fund(
            userId: UUID,
            amount: Money,
            clearing: UUID,
            entryType: LedgerEntryType,
            destination: String,
            note: String,
            auditKind: String,
            auditDetails: String,
            correlationId: String
        ): IO[AppError, Account] =
          if amount.amountMinor <= 0 then ZIO.fail(AppError.Validation("Amount must be > 0"))
          else
            for {
              transferId <- Random.nextUUID
              now        <- Clock.instant
              account    <- db.transaction {
                           val accounts = AccountRepo.lock(Set(userId), Set(clearing))
                           val userAcc  = accounts
                             .find(_.userId.contains(userId))
                             .getOrElse(throw AppError.NotFound("Account not found"))
                           val clearingAcc = accounts
                             .find(_.id == clearing)
                             .getOrElse(throw AppError.NotFound("System account not found"))

                           TransferRepo.insert(
                             Transfer(
                               id = transferId,
                               transferType = TransferType.ACH,
                               fromUserId = userId,
                               toUserId = None,
                               achDestination = Some(destination),
                               amount = amount,
                               note = Some(note),
                               status = TransferStatus.COMPLETED,
                               idempotencyKey = None,
                               riskFlag = false,
                               riskReason = None,
                               createdAt = now
                             )
                           )
                           LedgerRepo.move(
                             clearingAcc,
                             userAcc,
                             amount,
                             entryType,
                             transferId = Some(transferId),
                             overdraw = true
                           )
                           AuditRepo.append(
                             auditKind,
                             Some(userId),
                             correlationId,
                             s"amount=${amount.amountMinor} ${amount.currency}, $auditDetails"
                           )
                           // The account is locked, so nothing else has changed the balance.
                           userAcc.copy(balanceMinor = userAcc.balanceMinor + amount.amountMinor)
                         }
            } yield Account(
              account.id,
              account.userId,
              account.accountType,
              account.name,
              account.currency,
              account.balanceMinor,
              account.createdAt
            )
      }
    }

}
