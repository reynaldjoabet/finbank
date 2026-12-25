package migrantbank.service

import java.util.UUID

import com.augustnagro.magnum.*
import migrantbank.db.Db
import migrantbank.domain.*
import migrantbank.repo.*
import zio.*
import zio.json.*

trait AdminService {

  def pendingKyc(): IO[AppError, List[User]]

  def setKyc(
      userId: UUID,
      status: KycStatus,
      correlationId: String
  ): IO[AppError, Unit]

  def updateCardDelivery(
      cardId: UUID,
      status: DeliveryStatus,
      correlationId: String
  ): IO[AppError, Unit]

  def analytics(): IO[AppError, AdminService.Analytics]
  def audit(limit: Int): IO[AppError, List[AuditEvent]]
  def flaggedTransfers(limit: Int): IO[AppError, List[Transfer]]

}

object AdminService {

  final case class Analytics(
      totalUsers: Long,
      totalTransfers: Long,
      totalTransferVolumeMinor: Long,
      riskFlaggedTransfers: Long,
      openTickets: Long
  ) derives JsonEncoder,
        JsonDecoder,
        DbCodec

  val live: ZLayer[Db, Nothing, AdminService] =
    ZLayer.fromFunction { (db: Db) =>
      new AdminService {

        override def pendingKyc(): IO[AppError, List[User]] =
          db.query {
            UserRepo.listPendingKyc()
          }.map(_.map { u =>
            User(
              id = u.id,
              profile = UserProfile(
                u.firstName,
                u.lastName,
                u.dateOfBirth,
                u.phone,
                u.address,
                "***"
              ),
              kycStatus = u.kycStatus,
              role = u.role,
              createdAt = u.createdAt
            )
          })

        override def setKyc(
            userId: UUID,
            status: KycStatus,
            correlationId: String
        ): IO[AppError, Unit] =
          db.transaction {
            UserRepo.updateKyc(userId, status)
            AuditRepo.append(
              "admin_set_kyc",
              Some(userId),
              correlationId,
              s"status=$status"
            )
          }

        override def updateCardDelivery(
            cardId: UUID,
            status: DeliveryStatus,
            correlationId: String
        ): IO[AppError, Unit] =
          db.transaction {
            CardRepo.updateDelivery(cardId, status)
            AuditRepo.append(
              "admin_card_delivery",
              None,
              correlationId,
              s"cardId=$cardId status=$status"
            )
          }

        override def analytics(): IO[AppError, Analytics] =
          db.query {
            sql"""SELECT (SELECT count(*) FROM users),
                         count(*),
                         COALESCE(sum(amount_minor), 0)::bigint,
                         count(*) FILTER (WHERE risk_flag),
                         (SELECT count(*) FROM support_tickets WHERE status <> 'CLOSED')
                  FROM transfers"""
              .query[Analytics]
              .run()
              .head
          }

        override def audit(limit: Int): IO[AppError, List[AuditEvent]] =
          db.query(AuditRepo.listLatest(limit))

        override def flaggedTransfers(
            limit: Int
        ): IO[AppError, List[Transfer]] =
          db.query(TransferRepo.listFlagged(limit))
      }
    }

}
