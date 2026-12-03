package util.spotify

import com.typesafe.config.Config
import model.api.SpotifyHit
import play.api.Logger
import play.api.libs.json.JsArray
import play.api.libs.ws.{WSAuthScheme, WSClient, WSResponse}
import play.api.libs.ws.writeableOf_urlEncodedSimpleForm

import jakarta.inject.Inject
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class SpotifyAPI @Inject() (ws: WSClient, config: Config) {
  private val logger = Logger(getClass)

  def getToken(): Future[String] = {
    val clientId = config.getString("tijdloze.spotify.clientId")
    val clientSecret = config.getString("tijdloze.spotify.clientSecret")

    if (clientId.isEmpty || clientSecret.isEmpty) {
      throw new Exception("Unable to use Spotify API without clientId and clientSecret.")
    }

    val request = ws
      .url("https://accounts.spotify.com/api/token")
      .withAuth(
        username = clientId,
        password = clientSecret,
        WSAuthScheme.BASIC
      )

    request.post(Map("grant_type" -> "client_credentials")) map { response =>
      (response.json \ "access_token").as[String]
    }
  }

  def findNewSong(token: String, query: String, limit: Int): Future[Seq[SpotifyHit]] = {
    def request() = {
      val request = ws
        .url("https://api.spotify.com/v1/search")
        .addHttpHeaders("Authorization" -> s"Bearer $token")
        .addQueryStringParameters(
          "q" -> query,
          "type" -> "track",
          "market" -> "BE",
          "limit" -> s"$limit"
        )

      request.get()
    }

    def handleResponse(response: WSResponse) = {
      val items = (response.json \ "tracks" \ "items").as[JsArray]
      items.value.toSeq map { value =>
        val artists = (value \ "artists").as[JsArray]

        SpotifyHit(
          spotifyId = (value \ "id").as[String],
          title = (value \ "name").as[String],
          artist = (artists.value.head \ "name").as[String],
          album = (value \ "album" \ "name").as[String],
          year = Integer.parseInt((value \ "album" \ "release_date").as[String].take(4))
        )

      }
    }

    requestHandler(request, handleResponse)
  }

  def getArtistsFromTrack(token: String, trackId: String): Future[Seq[SpotifyArtist]] = {
    def request() = {
      val request = ws
        .url(s"https://api.spotify.com/v1/tracks/${trackId}")
        .addHttpHeaders("Authorization" -> s"Bearer $token")
        .addQueryStringParameters(
          "market" -> "BE"
        )

      request.get()
    }

    def handleResponse(response: WSResponse) = {
      val artists = (response.json \ "artists").as[JsArray]
      artists.value.toSeq map { artist =>
        SpotifyArtist(
          id = (artist \ "id").as[String],
          name = (artist \ "name").as[String]
        )
      }
    }

    requestHandler(request, handleResponse)
  }

  def requestHandler[T <: WSResponse, S](request: () => Future[T], process: T => S): Future[S] = {
    request() flatMap { response =>
      if (response.status == 429) {
        // pause for 1 second more than requested, just to be on the safe side
        val retryAfter = Integer.parseInt(response.header("Retry-After").get) + 1
        logger.warn(s"Spotify API rate limit reached, waiting for $retryAfter seconds.")
        // TODO: don't block the thread
        Thread.sleep(1000 * retryAfter)

        request() map process
      } else {
        Future.successful(process(response))
      }
    }
  }
}
