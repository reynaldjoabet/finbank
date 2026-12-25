package coinstar.wallet.persistence

import coinstar.wallet.domain.DomainError
import io.getquill.jdbczio.Quill
import io.getquill.SnakeCase
import zio.*

extension (quill: Quill.Postgres[SnakeCase]) {

  /**
    * Runs `work` in one transaction, which is rolled back when `work` fails. Inside another
    * transaction it joins that one.
    */
  def inTransaction[R, A](work: ZIO[R, DomainError, A]): ZIO[R, DomainError, A] =
    quill.transaction(work).mapError {
      case e: DomainError => e
      case e              => DomainError.External(s"DB error: ${e.getMessage}")
    }

}
