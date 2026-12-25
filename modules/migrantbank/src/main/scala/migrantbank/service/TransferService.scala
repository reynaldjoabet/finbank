package migrantbank.service

import java.util.UUID

import com.augustnagro.magnum.DbTx
import migrantbank.config.AppConfig
import migrantbank.db.Db
import migrantbank.domain.{*, given}
import migrantbank.repo.*
import zio.*

trait TransferService {

  def p2p(
      from: UUID,
      to: UUID,
      amount: Money,
      note: Option[String],
      idempotencyKey: Option[String],
      correlationId: String
  ): IO[AppError, Transfer]

  def ach(
      from: UUID,
      destination: String,
      amount: Money,
      note: Option[String],
      idempotencyKey: Option[String],
      correlationId: String
  ): IO[AppError, Transfer]

  def list(userId: UUID): IO[AppError, List[Transfer]]

  def adminSetStatus(
      transferId: UUID,
      status: TransferStatus,
      correlationId: String
  ): IO[AppError, Unit]

}

object TransferService {

  val live: ZLayer[Db & AppConfig, Nothing, TransferService] =
    ZLayer.fromFunction { (db: Db, cfg: AppConfig) =>
      new TransferService {

        private def risk(amount: Money): (Boolean, Option[String]) =
          if amount.amountMinor >= cfg.fraud.flagThresholdMinor then (
            true,
            Some("THRESHOLD_EXCEEDED")
          )
          else (false, None)

        override def p2p(
            from: UUID,
            to: UUID,
            amount: Money,
            note: Option[String],
            idempotencyKey: Option[String],
            correlationId: String
        ): IO[AppError, Transfer] =
          if from == to then ZIO.fail(AppError.Validation("Cannot transfer to self"))
          else
            create(
              TransferType.P2P,
              from,
              toUserId = Some(to),
              achDestination = None,
              amount,
              note,
              TransferStatus.COMPLETED,
              idempotencyKey
            ) { (transfer, accounts) =>
              LedgerRepo.move(
                accounts
                  .find(_.userId.contains(from))
                  .getOrElse(throw AppError.NotFound("Sender account not found")),
                accounts
                  .find(_.userId.contains(to))
                  .getOrElse(throw AppError.NotFound("Recipient account not found")),
                amount,
                LedgerEntryType.P2P,
                transferId = Some(transfer.id)
              )
              AuditRepo.append(
                "transfer_p2p",
                Some(from),
                correlationId,
                s"to=$to amount=${amount.amountMinor} ${amount.currency} flag=${transfer.riskFlag}"
              )
            }

        override def ach(
            from: UUID,
            destination: String,
            amount: Money,
            note: Option[String],
            idempotencyKey: Option[String],
            correlationId: String
        ): IO[AppError, Transfer] =
          if destination.trim.isEmpty then ZIO.fail(AppError.Validation("Destination required"))
          else
            create(
              TransferType.ACH,
              from,
              toUserId = None,
              achDestination = Some(destination),
              amount,
              note,
              TransferStatus.PROCESSING,
              idempotencyKey
            ) { (transfer, accounts) =>
              LedgerRepo.move(
                accounts
                  .find(_.userId.contains(from))
                  .getOrElse(throw AppError.NotFound("Sender account not found")),
                clearing(accounts),
                amount,
                LedgerEntryType.ACH,
                transferId = Some(transfer.id)
              )
              AuditRepo.append(
                "transfer_ach_created",
                Some(from),
                correlationId,
                s"dest=$destination amount=${amount.amountMinor} ${amount.currency} flag=${transfer.riskFlag}"
              )
            }

        private def clearing(accounts: List[AccountRow]): AccountRow =
          accounts
            .find(_.id == SystemAccounts.AchClearing)
            .getOrElse(throw AppError.NotFound("Clearing account not found"))

        /**
          * Locks the accounts, looks for an earlier transfer with the same key, and only then
          * stores this one and moves the money with `settle`, all in one transaction.
          */
        private def create(
            transferType: TransferType,
            from: UUID,
            toUserId: Option[UUID],
            achDestination: Option[String],
            amount: Money,
            note: Option[String],
            status: TransferStatus,
            idempotencyKey: Option[String]
        )(settle: DbTx ?=> (Transfer, List[AccountRow]) => Unit): IO[AppError, Transfer] =
          if amount.amountMinor <= 0 then ZIO.fail(AppError.Validation("Amount must be > 0"))
          else
            for {
              id            <- Random.nextUUID
              now           <- Clock.instant
              (flag, reason) = risk(amount)
              transfer       = Transfer(
                           id = id,
                           transferType = transferType,
                           fromUserId = from,
                           toUserId = toUserId,
                           achDestination = achDestination,
                           amount = amount,
                           note = note,
                           status = status,
                           idempotencyKey = idempotencyKey,
                           riskFlag = flag,
                           riskReason = reason,
                           createdAt = now
                         )
              stored <- db.transaction {
                          val accounts = AccountRepo.lock(
                            Set(from) ++ toUserId,
                            if (transferType == TransferType.ACH) Set(SystemAccounts.AchClearing)
                            else Set.empty
                          )
                          idempotencyKey
                            .flatMap(TransferRepo.findByIdempotency(from, transferType, _)) match {
                            case Some(earlier)
                                if earlier.amount == amount && earlier.toUserId == toUserId &&
                                  earlier.achDestination == achDestination =>
                              earlier
                            case Some(_) =>
                              throw AppError.Conflict(
                                "Idempotency-Key was used for a different transfer"
                              )
                            case None =>
                              TransferRepo.insert(transfer)
                              settle(transfer, accounts)
                              transfer
                          }
                        }
            } yield stored

        override def list(userId: UUID): IO[AppError, List[Transfer]] =
          db.query {
            TransferRepo.listByUser(userId, limit = 200)
          }

        override def adminSetStatus(
            transferId: UUID,
            status: TransferStatus,
            correlationId: String
        ): IO[AppError, Unit] =
          db.transaction {
            val finished =
              if (status == TransferStatus.PROCESSING) None
              else TransferRepo.finish(transferId, status)

            finished match {
              case Some(t) =>
                if (status == TransferStatus.FAILED) refund(t)
                AuditRepo.append(
                  "admin_transfer_status",
                  Some(t.fromUserId),
                  correlationId,
                  s"transferId=$transferId status=$status"
                )
              case None =>
                TransferRepo.findById(transferId) match {
                  case None                          => throw AppError.NotFound(s"Transfer $transferId not found")
                  case Some(t) if t.status == status => ()
                  case Some(t)                       =>
                    throw AppError.Conflict(s"Transfer is ${t.status} and can't become $status")
                }
            }
          }

        private def refund(t: Transfer)(using DbTx): Unit = {
          val accounts = AccountRepo.lock(Set(t.fromUserId), Set(SystemAccounts.AchClearing))
          LedgerRepo.move(
            clearing(accounts),
            accounts
              .find(_.userId.contains(t.fromUserId))
              .getOrElse(throw AppError.NotFound("Sender account not found")),
            t.amount,
            LedgerEntryType.ACH_REVERSAL,
            transferId = Some(t.id),
            insufficient = "Clearing insufficient"
          )
        }
      }
    }

}
