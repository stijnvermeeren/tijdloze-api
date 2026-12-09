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
import java.util.Locale
import java.util.UUID
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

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

  private var cachedSearchGroupId: Option[Future[String]] = None

  private def searchGroupId: Future[String] = synchronized {
    cachedSearchGroupId match {
      case Some(future) => future
      case None =>
        val future = loadOrCreateSearchGroup()
        cachedSearchGroupId = Some(future)
        future.onComplete {
          case Failure(_) =>
            synchronized {
              if (cachedSearchGroupId.contains(future)) cachedSearchGroupId = None
            }
          case Success(_) => ()
        }
        future
    }
  }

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
      val query = (artistNames :+ songTitle)
        .filter(_.trim.nonEmpty)
        .map(name => s"\"${name.trim}\"")
        .appended("official music video")
        .mkString(" ")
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
          Future.successful(parseVideos(response.json).headOption.filter(_.channelVerified))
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

  private val adContainerKeys = Set(
    "ad",
    "ads",
    "adslotrenderer",
    "promotedvideorenderer",
    "promotedsparklestextsearchrenderer"
  )

  private def parseVideos(value: JsValue, insideAd: Boolean = false): Seq[YoutubeVideo] = value match {
    case array: JsArray =>
      array.value.toSeq.flatMap(parseVideos(_, insideAd))
    case obj: JsObject =>
      val isAd = insideAd || isAdResult(obj)
      val row =
        if (isAd) None
        else for {
          id <- firstString(obj, Seq("video_id", "videoId"))
          title <- firstString(obj, Seq("title"))
          channel <- firstString(obj, Seq("channel_name", "channelTitle", "channel"))
        } yield YoutubeVideo(
          id,
          title,
          channel,
          (obj \ "channel_verified").asOpt[Boolean]
            .orElse((obj \ "channelVerified").asOpt[Boolean])
            .getOrElse(false)
        )

      row.toSeq ++ obj.fields.toSeq.flatMap { case (key, child) =>
        parseVideos(child, isAd || adContainerKeys.contains(key.toLowerCase(Locale.ROOT)))
      }
    case _ => Seq.empty
  }

  private def isAdResult(obj: JsObject): Boolean = {
    val adFlags = Seq("is_ad", "isAd", "is_sponsored", "isSponsored", "is_promoted", "isPromoted")
    val markedByFlag = adFlags.exists(name => (obj \ name).asOpt[Boolean].contains(true))
    val markedByType = Seq("type", "result_type", "resultType").exists { name =>
      (obj \ name).asOpt[String].exists(value =>
        Set("ad", "sponsored", "promoted").contains(value.toLowerCase(Locale.ROOT))
      )
    }

    markedByFlag || markedByType
  }

  private def firstString(obj: JsObject, names: Seq[String]): Option[String] =
    names.iterator.flatMap(name => (obj \ name).asOpt[String]).find(_.trim.nonEmpty)
}
