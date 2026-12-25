package coinstar.wallet.persistence

import java.time.Instant
import java.util.UUID

import coinstar.wallet.domain.{DomainError, given}
import io.getquill.*
import io.getquill.jdbczio.Quill
import zio.*

trait IdempotencyRepo {

  def get(userId: UUID, key: String): IO[DomainError, Option[IdempotencyRow]]

  /**
    * Stores the row; false if the key is taken. While another transaction holds the same key, it
    * waits for that one to end.
    */
  def claim(row: IdempotencyRow): IO[DomainError, Boolean]

  /**
    * Fills in the response of a claimed key.
    */
  def complete(userId: UUID, key: String, responseJson: String): IO[DomainError, Unit]

  def transaction[R, A](work: ZIO[R, DomainError, A]): ZIO[R, DomainError, A]

}

final class IdempotencyRepoLive(quill: Quill.Postgres[SnakeCase]) extends IdempotencyRepo {

  import quill.*

  private inline def table = quote(
    querySchema[IdempotencyRow]("idempotency_keys")
  )

  override def get(
      userId: UUID,
      key: String
  ): IO[DomainError, Option[IdempotencyRow]] =
    run(table.filter(r => r.userId == lift(userId) && r.idemKey == lift(key)))
      .map(_.headOption)
      .mapError(e => DomainError.External(s"DB error: ${e.getMessage}"))

  override def claim(row: IdempotencyRow): IO[DomainError, Boolean] =
    run(table.insertValue(lift(row)).onConflictIgnore(_.userId, _.idemKey))
      .mapBoth(e => DomainError.External(s"DB error: ${e.getMessage}"), _ == 1)

  override def complete(
      userId: UUID,
      key: String,
      responseJson: String
  ): IO[DomainError, Unit] =
    run(
      table
        .filter(r => r.userId == lift(userId) && r.idemKey == lift(key))
        .update(_.responseJson -> lift(responseJson))
    ).mapError(e => DomainError.External(s"DB error: ${e.getMessage}"))
      .flatMap { updated =>
        if (updated == 1) ZIO.unit
        else ZIO.fail(DomainError.Internal("Idempotency key missing after claim"))
      }

  override def transaction[R, A](work: ZIO[R, DomainError, A]): ZIO[R, DomainError, A] =
    quill.inTransaction(work)

}

object IdempotencyRepoLive {

  val layer: ZLayer[Quill.Postgres[SnakeCase], Nothing, IdempotencyRepo] =
    ZLayer.fromFunction(new IdempotencyRepoLive(_))

}
