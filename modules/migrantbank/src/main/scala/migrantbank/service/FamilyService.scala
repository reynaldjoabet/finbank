package migrantbank.service

import java.util.UUID

import migrantbank.db.Db
import migrantbank.domain.{*, given}
import migrantbank.repo.*
import zio.*

trait FamilyService {

  def create(
      owner: UUID,
      members: Set[UUID],
      correlationId: String
  ): IO[AppError, FamilyGroup]

  def list(owner: UUID): IO[AppError, List[FamilyGroup]]

  def distribute(
      owner: UUID,
      groupId: UUID,
      payouts: Map[UUID, Money],
      correlationId: String
  ): IO[AppError, List[Transfer]]

}

object FamilyService {

  val live: ZLayer[Db, Nothing, FamilyService] =
    ZLayer.fromFunction { (db: Db) =>
      new FamilyService {

        override def create(
            owner: UUID,
            members: Set[UUID],
            correlationId: String
        ): IO[AppError, FamilyGroup] =
          if members.isEmpty then ZIO.fail(AppError.Validation("At least 1 member required"))
          else
            for {
              id   <- Random.nextUUID
              now  <- Clock.instant
              group = FamilyGroup(id, owner, members, now)
              _    <- db.transaction {
                     FamilyRepo.create(group)
                     AuditRepo.append(
                       "family_group_created",
                       Some(owner),
                       correlationId,
                       s"members=${members.size}"
                     )
                   }
            } yield group

        override def list(owner: UUID): IO[AppError, List[FamilyGroup]] =
          db.query {
            FamilyRepo.listByOwner(owner)
          }

        override def distribute(
            owner: UUID,
            groupId: UUID,
            payouts: Map[UUID, Money],
            correlationId: String
        ): IO[AppError, List[Transfer]] =
          if payouts.isEmpty then ZIO.fail(AppError.Validation("No payouts"))
          else
            for {
              group <- db.query(FamilyRepo.get(groupId)).flatMap {
                         ZIO
                           .fromOption(_)
                           .orElseFail(
                             AppError.NotFound(s"Family group $groupId not found")
                           )
                       }
              _ <- ZIO
                     .fail(AppError.Forbidden("Only owner can distribute"))
                     .when(group.ownerUserId != owner)

              _ <- ZIO
                     .fail(AppError.Validation("Cannot transfer to self"))
                     .when(payouts.contains(owner))

              // Validation logic
              _ <- ZIO.foreachDiscard(payouts.toList) { case (uid, m) =>
                     for {
                       _ <- ZIO
                              .fail(AppError.Validation(s"Recipient $uid not in group"))
                              .unless(group.memberUserIds.contains(uid))
                       _ <- ZIO
                              .fail(AppError.Validation("Amount must be > 0"))
                              .when(m.amountMinor <= 0)
                     } yield ()
                   }

              currency = payouts.head._2.currency
              _       <- ZIO.foreachDiscard(payouts.values) { m =>
                     ZIO
                       .fail(AppError.Validation("Currency mismatch"))
                       .when(m.currency != currency)
                   }

              now       <- Clock.instant
              transfers <- ZIO.foreach(payouts.toList) { case (toUser, amount) =>
                             Random.nextUUID.map(id =>
                               Transfer(
                                 id = id,
                                 transferType = TransferType.P2P,
                                 fromUserId = owner,
                                 toUserId = Some(toUser),
                                 achDestination = None,
                                 amount = amount,
                                 note = Some(s"Family Mode group=$groupId"),
                                 status = TransferStatus.COMPLETED,
                                 idempotencyKey = None,
                                 riskFlag = false,
                                 riskReason = None,
                                 createdAt = now
                               )
                             )
                           }

              _ <- db.transaction {
                     val accounts = AccountRepo
                       .lock(payouts.keySet + owner)
                       .flatMap(a => a.userId.map(_ -> a))
                       .toMap
                     val ownerAcc = accounts
                       .getOrElse(owner, throw AppError.NotFound("Owner account not found"))

                     transfers.foreach { t =>
                       val toUser = t.toUserId.getOrElse(owner)
                       val toAcc  = accounts.getOrElse(
                         toUser,
                         throw AppError.NotFound(s"Recipient account not found: $toUser")
                       )
                       TransferRepo.insert(t)
                       LedgerRepo.move(
                         ownerAcc,
                         toAcc,
                         t.amount,
                         LedgerEntryType.FAMILY,
                         transferId = Some(t.id)
                       )
                     }

                     val total = payouts.values.map(m => BigInt(m.amountMinor)).sum
                     AuditRepo.append(
                       "family_distribute",
                       Some(owner),
                       correlationId,
                       s"groupId=$groupId transfers=${transfers.size} total=$total $currency"
                     )
                   }
            } yield transfers
      }
    }

}
