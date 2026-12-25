package coinstar.wallet.service

import coinstar.wallet.domain.{DomainError, UserId}
import coinstar.wallet.persistence.{IdempotencyRepo, IdempotencyRow}
import zio.*
import zio.json.*

trait IdempotencyService {

  /**
    * Generic idempotency wrapper.
    *
    *   - key uniqueness is per-user
    *   - requestHash must remain stable for a given key
    *   - stores ONLY successful responses (you can extend this to store failures too)
    *   - runs `fa` and stores its response in one transaction, so `fa` must have no effect outside
    *     the database. A second request with the same key waits for the first one.
    */
  def run[R, A: JsonEncoder: JsonDecoder](
      userId: UserId,
      key: String,
      requestHash: String
  )(fa: ZIO[R, DomainError, A]): ZIO[R, DomainError, A]

}

object IdempotencyService {

  def run[R, A: JsonEncoder: JsonDecoder](
      userId: UserId,
      key: String,
      requestHash: String
  )(fa: ZIO[R, DomainError, A]): ZIO[IdempotencyService & R, DomainError, A] =
    ZIO.serviceWithZIO[IdempotencyService](_.run(userId, key, requestHash)(fa))

}

final class IdempotencyServiceLive(repo: IdempotencyRepo) extends IdempotencyService {

  override def run[R, A: JsonEncoder: JsonDecoder](
      userId: UserId,
      key: String,
      requestHash: String
  )(fa: ZIO[R, DomainError, A]): ZIO[R, DomainError, A] =
    repo.transaction {
      for {
        now     <- Clock.instant
        claimed <-
          repo.claim(IdempotencyRow(userId.value, key, requestHash, responseJson = "", now))
        result <-
          if (claimed) fa.tap(a => repo.complete(userId.value, key, a.toJson))
          else stored[A](userId, key, requestHash)
      } yield result
    }

  private def stored[A: JsonDecoder](
      userId: UserId,
      key: String,
      requestHash: String
  ): IO[DomainError, A] =
    repo
      .get(userId.value, key)
      .someOrFail(DomainError.Internal("Idempotency key missing"))
      .flatMap { row =>
        if (row.requestHash != requestHash)
          ZIO.fail(DomainError.Conflict("Idempotency-Key reuse with different payload"))
        else
          ZIO
            .fromEither(row.responseJson.fromJson[A])
            .mapError(err =>
              DomainError.Internal(s"Stored idempotency response is not decodable: $err")
            )
      }

}

object IdempotencyServiceLive {

  val layer: ZLayer[IdempotencyRepo, Nothing, IdempotencyService] =
    ZLayer.fromFunction(new IdempotencyServiceLive(_))

}
