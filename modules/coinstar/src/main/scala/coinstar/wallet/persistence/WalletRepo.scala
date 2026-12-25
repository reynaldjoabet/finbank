package coinstar.wallet.persistence

import coinstar.wallet.domain.{Asset, DomainError, UserId, Wallet, WalletId, given}
import io.getquill.*
import io.getquill.jdbczio.Quill
import zio.*

trait WalletRepo {

  def findById(userId: UserId, walletId: WalletId): IO[DomainError, Wallet]

  def findByUserAndAsset(
      userId: UserId,
      asset: Asset
  ): IO[DomainError, Option[Wallet]]

  def listByUser(userId: UserId): IO[DomainError, List[Wallet]]
  def createIfMissing(userId: UserId, asset: Asset): IO[DomainError, Wallet]

  /**
    * Adds to the balance in one statement, so concurrent credits all count.
    */
  def credit(walletId: WalletId, amountMinor: Long): IO[DomainError, Unit]

  def ping: IO[DomainError, Unit]

}

object WalletRepo {

  def findById(
      userId: UserId,
      walletId: WalletId
  ): ZIO[WalletRepo, DomainError, Wallet] =
    ZIO.serviceWithZIO[WalletRepo](_.findById(userId, walletId))

  def listByUser(userId: UserId): ZIO[WalletRepo, DomainError, List[Wallet]] =
    ZIO.serviceWithZIO[WalletRepo](_.listByUser(userId))

  def createIfMissing(
      userId: UserId,
      asset: Asset
  ): ZIO[WalletRepo, DomainError, Wallet] =
    ZIO.serviceWithZIO[WalletRepo](_.createIfMissing(userId, asset))

  def credit(walletId: WalletId, amountMinor: Long): ZIO[WalletRepo, DomainError, Unit] =
    ZIO.serviceWithZIO[WalletRepo](_.credit(walletId, amountMinor))

  def ping: ZIO[WalletRepo, DomainError, Unit] =
    ZIO.serviceWithZIO[WalletRepo](_.ping)

}

final class WalletRepoLive(quill: Quill.Postgres[SnakeCase]) extends WalletRepo {

  import quill.*

  private inline def wallets = quote(querySchema[WalletRow]("wallets"))

  private def toDomain(row: WalletRow): IO[DomainError, Wallet] =
    Asset.fromCode(row.asset) match {
      case Left(err) =>
        ZIO.fail(
          DomainError.Internal(
            s"DB contains unsupported asset '${row.asset}': $err"
          )
        )
      case Right(asset) =>
        ZIO.succeed(
          Wallet(
            id = WalletId(row.id),
            userId = UserId(row.userId),
            asset = asset,
            balanceMinor = row.balanceMinor,
            version = row.version,
            createdAt = row.createdAt
          )
        )
    }

  override def ping: IO[DomainError, Unit] =
    run(quote(infix"SELECT 1".as[Query[Int]])).unit
      .mapError(e => DomainError.External(s"DB ping failed: ${e.getMessage}"))

  override def findById(
      userId: UserId,
      walletId: WalletId
  ): IO[DomainError, Wallet] =
    run(
      wallets.filter(w => w.id == lift(walletId.value) && w.userId == lift(userId.value))
    ).map(_.headOption)
      .mapError(e => DomainError.External(s"DB error: ${e.getMessage}"))
      .flatMap {
        case None      => ZIO.fail(DomainError.NotFound("Wallet not found"))
        case Some(row) => toDomain(row)
      }

  override def findByUserAndAsset(
      userId: UserId,
      asset: Asset
  ): IO[DomainError, Option[Wallet]] =
    run(
      wallets.filter(w => w.userId == lift(userId.value) && w.asset == lift(asset.code))
    ).map(_.headOption)
      .mapError(e => DomainError.External(s"DB error: ${e.getMessage}"))
      .flatMap(ZIO.foreach(_)(toDomain))

  override def listByUser(userId: UserId): IO[DomainError, List[Wallet]] =
    run(wallets.filter(_.userId == lift(userId.value)))
      .mapError(e => DomainError.External(s"DB error: ${e.getMessage}"))
      .flatMap(rows => ZIO.foreach(rows)(toDomain))

  override def createIfMissing(
      userId: UserId,
      asset: Asset
  ): IO[DomainError, Wallet] =
    // Insert first and look afterwards: of two concurrent calls, one inserts and both find it.
    for {
      now <- Clock.instant
      id  <- Random.nextUUID
      row  = WalletRow(
              id,
              userId.value,
              asset.code,
              balanceMinor = 0L,
              version = 0L,
              createdAt = now
            )
      _ <- run(wallets.insertValue(lift(row)).onConflictIgnore(_.userId, _.asset))
             .mapError(e => DomainError.External(s"DB insert failed: ${e.getMessage}"))
      wallet <- findByUserAndAsset(userId, asset)
                  .someOrFail(DomainError.Internal("Wallet missing after insert"))
    } yield wallet

  override def credit(walletId: WalletId, amountMinor: Long): IO[DomainError, Unit] =
    run(
      wallets
        .filter(_.id == lift(walletId.value))
        .update(
          w => w.balanceMinor -> (w.balanceMinor + lift(amountMinor)),
          w => w.version      -> (w.version + 1L)
        )
    ).mapError(e => DomainError.External(s"DB update failed: ${e.getMessage}"))
      .flatMap { updatedRows =>
        if (updatedRows == 1) ZIO.unit
        else ZIO.fail(DomainError.NotFound("Wallet not found"))
      }

}

object WalletRepoLive {

  val layer: ZLayer[Quill.Postgres[SnakeCase], Nothing, WalletRepo] =
    ZLayer.fromFunction(new WalletRepoLive(_))

}
