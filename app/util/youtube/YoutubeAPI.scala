package util.youtube

import com.typesafe.config.Config
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.libs.ws.JsonBodyWritables.writeableOf_JsValue
import play.api.libs.ws.{WSClient, WSResponse}

import jakarta.inject.{Inject, Singleton}
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

final case class YoutubeVideo(id: String, title: String, channelTitle: String, channelVerified: Boolean)

@Singleton
class YoutubeAPI @Inject()(
  ws: WSClient,
  config: Config,
  actorSystem: ActorSystem
)(implicit ec: ExecutionContext) {
  private val apiKey = config.getString("tijdloze.scrapewise.apiKey")
  private val baseUrl = "https://portal.scrapewise.ai/api/scraper-api/api"
  private val searchGroupName = "Tijdloze YouTube video crawler"
  private var nextRequestAtNanos = 0L

  private lazy val searchGroupId: Future[String] = loadOrCreateSearchGroup()

  def isConfigured: Boolean = apiKey.nonEmpty

  def ensureReady(): Future[Unit] = {
    if (!isConfigured) Future.failed(new IllegalStateException("tijdloze.scrapewise.apiKey is not configured"))
    else searchGroupId.map(_ => ())
  }

  def findOfficialVideo(
    songTitle: String,
    artistNames: Seq[String]
  ): Future[Option[YoutubeVideo]] = {
    if (!isConfigured) {
      Future.failed(new IllegalStateException("tijdloze.scrapewise.apiKey is not configured"))
    } else {
      val query = (artistNames :+ songTitle :+ "official video").filter(_.trim.nonEmpty).mkString(" ")
      val searchUrl =
        s"https://www.youtube.com/results?search_query=${URLEncoder.encode(query, StandardCharsets.UTF_8)}"

      searchGroupId.flatMap { groupId =>
        waitForRequestSlot().flatMap { _ =>
          ws.url(s"$baseUrl/scraper-simple/url-based")
            .addHttpHeaders("Authorization" -> s"Bearer $apiKey")
            .addQueryStringParameters("useCache" -> "false")
            .post(Json.obj(
              "name" -> s"YouTube search: $query",
              "groupId" -> groupId,
              "url" -> searchUrl
            ))
        }
      }.flatMap { response =>
        if (response.status < 200 || response.status >= 300) {
          Future.failed(apiError(response, "YouTube search"))
        } else {
          val candidates = parseVideos(response.json).distinct
          val accepted = candidates.filter(video => isStrongOfficialMatch(video, songTitle, artistNames))
          Future.successful(accepted.sortBy(video => if (hasOfficialTitle(video.title)) 0 else 1).headOption)
        }
      }
    }
  }

  private def loadOrCreateSearchGroup(): Future[String] = {
    ws.url(s"$baseUrl/scraper/group/list")
      .addHttpHeaders("Authorization" -> s"Bearer $apiKey")
      .get()
      .flatMap { response =>
        if (response.status < 200 || response.status >= 300) {
          Future.failed(apiError(response, "Scrapewise group lookup"))
        } else {
          val group = response.json.as[JsArray].value.find { value =>
            (value \ "name").asOpt[String].contains(searchGroupName)
          }
          group match {
            case Some(value) =>
              (value \ "id").asOpt[String] match {
                case Some(id) => Future.successful(id)
                case None => Future.failed(new RuntimeException("Scrapewise group response has no id"))
              }
            case None => createSearchGroup()
          }
        }
      }
  }

  private def createSearchGroup(): Future[String] = {
    ws.url(s"$baseUrl/scraper/group")
      .addHttpHeaders(
        "Authorization" -> s"Bearer $apiKey",
        "Idempotency-Key" -> UUID.randomUUID().toString
      )
      .put(Json.obj(
        "name" -> searchGroupName,
        "startType" -> "NONE",
        "description" -> "Stores one-off YouTube search results for the Tijdloze API."
      ))
      .flatMap { response =>
        if (response.status < 200 || response.status >= 300) {
          Future.failed(apiError(response, "Scrapewise group creation"))
        } else {
          (response.json \ "id").asOpt[String] match {
            case Some(id) => Future.successful(id)
            case None => Future.failed(new RuntimeException("Scrapewise group creation response has no id"))
          }
        }
      }
  }

  private def apiError(response: WSResponse, operation: String): RuntimeException = {
    val message = Try(Json.parse(response.body)).toOption
      .flatMap(json => (json \ "errors").asOpt[JsArray])
      .flatMap(_.value.headOption)
      .flatMap(error => (error \ "message").asOpt[String])
      .getOrElse(response.body.replaceAll("\\s+", " ").trim.take(300))
    new RuntimeException(s"$operation failed (HTTP ${response.status}): $message")
  }

  private def waitForRequestSlot(): Future[Unit] = {
    val delayNanos = synchronized {
      val now = System.nanoTime()
      val requestAt = math.max(now, nextRequestAtNanos)
      nextRequestAtNanos = requestAt + 1.second.toNanos
      requestAt - now
    }

    if (delayNanos <= 0) Future.successful(())
    else after(FiniteDuration(delayNanos, NANOSECONDS), actorSystem.scheduler)(Future.successful(()))
  }

  private def parseVideos(value: JsValue): Seq[YoutubeVideo] = value match {
    case array: JsArray =>
      array.value.toSeq.flatMap(parseVideos)
    case obj: JsObject =>
      val row = for {
        id <- firstString(obj, Seq("video_id", "videoId"))
        title <- firstString(obj, Seq("title"))
        channel <- firstString(obj, Seq("channel_name", "channelTitle", "channel"))
        if id.nonEmpty && title.nonEmpty && channel.nonEmpty
      } yield YoutubeVideo(
        id,
        title,
        channel,
        (obj \ "channel_verified").asOpt[Boolean].getOrElse(false)
      )

      row.toSeq ++ obj.values.toSeq.flatMap(parseVideos)
    case _ => Seq.empty
  }

  private def firstString(obj: JsObject, names: Seq[String]): Option[String] =
    names.iterator.flatMap(name => (obj \ name).asOpt[String]).find(_.trim.nonEmpty)

  private def isStrongOfficialMatch(
    video: YoutubeVideo,
    songTitle: String,
    artistNames: Seq[String]
  ): Boolean = {
    val title = normalize(video.title)
    val channel = normalize(video.channelTitle)
    val normalizedSongTitle = normalize(songTitle)
    val validArtists = artistNames.map(normalize).filter(_.nonEmpty)
    val titleHasSong = containsPhrase(title, normalizedSongTitle)
    val excludedTitle = Seq(
      "live",
      "lyrics",
      "lyric",
      "karaoke",
      "cover",
      "reaction",
      "tribute",
      "instrumental",
      "remix",
      "audio",
      "nightcore",
      "slowed",
      "sped up",
      "fan made",
      "fanmade",
      "compilation",
      "teaser",
      "trailer",
      "performance",
      "session",
      "concert"
    ).exists(containsPhrase(title, _))
    val titleHasArtist = validArtists.exists(containsPhrase(title, _))
    val officialChannelHasArtist = validArtists.exists { artist =>
      val channelHasArtist = containsPhrase(channel, artist)
      val exactArtistChannel = channel == artist
      channelHasArtist && (
        exactArtistChannel ||
          video.channelVerified ||
          containsPhrase(channel, "official") ||
          containsPhrase(channel, "vevo") ||
          channel.endsWith(" topic")
      )
    }

    titleHasSong &&
      !excludedTitle &&
      ((hasOfficialTitle(video.title) && titleHasArtist) || officialChannelHasArtist)
  }

  private def hasOfficialTitle(title: String): Boolean = {
    val normalized = normalize(title)
    Seq(
      "official video",
      "official music video",
      "official hd music video",
      "official 4k music video",
      "official video clip",
      "official visualizer",
      "music video official"
    )
      .exists(containsPhrase(normalized, _))
  }

  private def containsPhrase(text: String, phrase: String): Boolean =
    phrase.nonEmpty && s" $text ".contains(s" $phrase ")

  private def normalize(value: String): String =
    Normalizer
      .normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
      .replaceAll("\\p{M}", "")
      .replaceAll("[^a-z0-9]+", " ")
      .trim
}
