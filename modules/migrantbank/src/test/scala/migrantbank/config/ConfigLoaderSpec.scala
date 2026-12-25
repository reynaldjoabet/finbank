package migrantbank.config

import zio.test.*

object ConfigLoaderSpec extends ZIOSpecDefault {

  override def spec: Spec[Any, Any] =
    suite("ConfigLoader")(
      test("reads the application.conf that ships with the server") {
        ConfigLoader.load.map { config =>
          assertTrue(
            config.http.port == 8080,
            config.db.maxPoolSize == 10,
            config.security.jwt.refreshTokenDays == 30
          )
        }
      }
    )

}
