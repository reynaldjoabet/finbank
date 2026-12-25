package coinstar.wallet

import java.util.UUID

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.flywaydb.core.Flyway
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import zio.*
import javax.sql.DataSource

/**
  * One PostgreSQL container per test JVM, and a database of its own for each test: a copy of a
  * template in which the real migrations have run.
  */
object TestDatabase {

  private val Image =
    "postgres:19-alpine@sha256:6b82e2d3451fb17269ec8993e3aaad8e02f8d729c8c207a0a3cb83a3e938b6b8"

  private val Template = "template_app"

  private lazy val container: PostgreSQLContainer = {
    val c = new PostgreSQLContainer(
      DockerImageName.parse(Image).asCompatibleSubstituteFor("postgres")
    )
    val _ = c.withPassword(UUID.randomUUID().toString)
    c.setCommand("postgres", "-c", "max_connections=300", "-c", "fsync=off")
    c.start()
    execute(c, s"CREATE DATABASE $Template")
    val _ = Flyway
      .configure()
      .dataSource(url(c, Template), c.getUsername, c.getPassword)
      .locations("classpath:db/migration")
      .load()
      .migrate()
    // A database with open connections can't be copied.
    execute(c, s"ALTER DATABASE $Template WITH ALLOW_CONNECTIONS false")
    c
  }

  private def url(c: PostgreSQLContainer, database: String): String =
    s"jdbc:postgresql://${c.getHost}:${c.getMappedPort(5432)}/$database"

  private def execute(c: PostgreSQLContainer, statement: String): Unit =
    scala.util.Using.resource(
      java.sql.DriverManager.getConnection(url(c, "postgres"), c.getUsername, c.getPassword)
    ) { connection =>
      val _ = connection.createStatement().execute(statement)
    }

  /**
    * The JDBC address, user and password of a new database, dropped at the end of the scope.
    */
  val fresh: ZIO[Scope, Throwable, (String, String, String)] =
    ZIO
      .acquireRelease(
        ZIO.attemptBlocking {
          val name = s"test_${UUID.randomUUID().toString.replace("-", "")}"
          execute(container, s"CREATE DATABASE $name TEMPLATE $Template")
          name
        }
      )(name => ZIO.attemptBlocking(execute(container, s"DROP DATABASE $name WITH (FORCE)")).orDie)
      .map(name => (url(container, name), container.getUsername, container.getPassword))

  val dataSource: ZLayer[Any, Throwable, DataSource] =
    ZLayer.scoped {
      for {
        (url, user, password) <- fresh
        ds                    <- ZIO.fromAutoCloseable(
                ZIO.attemptBlocking {
                  val config = new HikariConfig()
                  config.setJdbcUrl(url)
                  config.setUsername(user)
                  config.setPassword(password)
                  config.setMaximumPoolSize(8)
                  new HikariDataSource(config)
                }
              )
      } yield ds
    }

}
