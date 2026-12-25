package migrantbank.db

import java.sql.SQLException

import com.augustnagro.magnum.*
import migrantbank.config.AppConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import migrantbank.domain.AppError
import org.flywaydb.core.Flyway
import zio.*
import javax.sql.DataSource

trait Db {

  def transactor: UIO[Transactor]
  def query[A](f: DbCon ?=> A): IO[AppError, A]

  /**
    * Runs `f` in one transaction. Any exception rolls it back; an [[AppError]] thrown by `f` comes
    * out as that error.
    *
    * `f` may run more than once: after a deadlock or serialization failure the whole transaction is
    * tried again, so it must have no effect outside the database.
    */
  def transaction[A](f: DbTx ?=> A): IO[AppError, A]

  def dataSource: UIO[DataSource]

}

object Db {

  private val UniqueViolation     = "23505"
  private val ForeignKeyViolation = "23503"
  private val RolledBackStates    = Set("40001", "40P01") // serialization failure, deadlock

  /**
    * Magnum wraps the driver's exception, so look for it along the causes.
    */
  private def sqlState(t: Throwable): Option[String] =
    Iterator
      .unfold(Option(t))(_.map(e => (e, Option(e.getCause))))
      .collectFirst { case e: SQLException => e.getSQLState }
      .flatMap(Option(_))

  private def toAppError(t: Throwable): AppError =
    t match {
      case e: AppError => e
      case _           =>
        sqlState(t) match {
          case Some(UniqueViolation)     => AppError.Conflict("Already exists")
          case Some(ForeignKeyViolation) => AppError.NotFound("A referenced record was not found")
          case _                         => AppError.Internal("Database error", Some(t))
        }
    }

  private val retryRolledBack: Schedule[Any, Throwable, Any] =
    (Schedule.exponential(10.millis).jittered && Schedule.recurs(3))
      .whileInput[Throwable](t => sqlState(t).exists(RolledBackStates.contains))

  val live: ZLayer[AppConfig, Throwable, Db] =
    ZLayer.scoped {
      for {
        cfg <- ZIO.service[AppConfig]
        ds  <- ZIO.acquireRelease(
                ZIO.attempt {
                  val hc = new HikariConfig()
                  hc.setJdbcUrl(cfg.db.jdbcUrl)
                  hc.setUsername(cfg.db.user)
                  hc.setPassword(cfg.db.password)
                  hc.setMaximumPoolSize(cfg.db.maxPoolSize)
                  hc.setPoolName("migrantbank-hikari")
                  new HikariDataSource(hc)
                }
              )(ds => ZIO.attempt(ds.close()).orDie)

        // Flyway migration remains the same
        _ <- ZIO
               .attempt {
                 Flyway
                   .configure()
                   .dataSource(ds)
                   .locations("classpath:db/migration")
                   .load()
                   .migrate()
               }
               .tapError(e => ZIO.logError(s"Flyway migration failed: ${e.getMessage}"))

        // Create the Magnum Transactor
        xa = Transactor(ds)

      } yield new Db {
        override val dataSource: UIO[DataSource] = ZIO.succeed(ds)
        override val transactor: UIO[Transactor] = ZIO.succeed(xa)

        override def query[A](f: DbCon ?=> A): IO[AppError, A] =
          ZIO.attemptBlocking(xa.connect(f)).mapError(toAppError)

        override def transaction[A](f: DbTx ?=> A): IO[AppError, A] =
          ZIO.attemptBlocking(xa.transact(f)).retry(retryRolledBack).mapError(toAppError)
      }
    }

}
