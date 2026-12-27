package util.coverartarchive

import com.typesafe.config.Config
import play.api.libs.ws.WSClient

import jakarta.inject.Inject
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class CoverArtArchiveAPI @Inject()(ws: WSClient, config: Config) {
  def searchAlbum(musicbrainzId: String): Future[Option[String]] = {
    val baseUrl = config.getString("tijdloze.covers.serviceUrl").stripSuffix("/")
    if (baseUrl.isEmpty) {
      Future.failed(new IllegalStateException("tijdloze.covers.serviceUrl must be configured"))
    } else {
      ws.url(s"$baseUrl/$musicbrainzId.jpg").get().flatMap { response =>
        response.status match {
          case 200 => Future.successful(Some(musicbrainzId))
          case 404 => Future.successful(None)
          case status =>
            Future.failed(new RuntimeException(s"Cover service returned HTTP $status for $musicbrainzId"))
        }
      }
    }
  }
}
