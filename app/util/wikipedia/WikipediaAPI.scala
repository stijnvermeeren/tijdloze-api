package util.wikipedia

import model.db.dao.WikipediaContentDAO
import play.api.Logging
import play.api.libs.json.{JsObject, JsString}
import play.api.libs.ws.{WSClient, WSRequest}

import jakarta.inject.Inject
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.util.control.NonFatal

class WikipediaAPI @Inject()(
  ws: WSClient,
  wikipediaContentDAO: WikipediaContentDAO
) extends Logging {
  private def request(language: String, title: String): WSRequest = {
    ws
      .url(s"https://${language}.wikipedia.org/w/api.php")
      .withQueryStringParameters(
        "format" -> "json",
        "action" -> "query",
        "prop" -> "extracts",
        "titles" -> title,
        "exintro" -> ""
      )
      .addHttpHeaders(
        "User-Agent" -> s"tijdloze.rocks crawler (https://tijdloze.rocks)"
      )
  }

  def extractByUrl(url: String): Future[Option[String]] = {
    val pattern = """https://([a-z]+)\.wikipedia\.org/wiki/(.+)""".r
    url match {
      case pattern(language, title) =>
        request(language, java.net.URLDecoder.decode(title, "UTF-8")).get().map { response =>
          val items = (response.json \ "query" \ "pages").as[JsObject]
          items.values.headOption.map(_.as[JsObject]) flatMap { value =>
            (value \ "extract").toOption flatMap { extract =>
              Option(extract.as[JsString].value).filter(_.nonEmpty)
            }
          }
        }
      case _ =>
        Future.successful(None)
    }
  }

  def reload(url: String): Future[Unit] = {
    extractByUrl(url) flatMap {
      case Some(content) =>
        wikipediaContentDAO.insertOrUpdate(url, content)
      case None =>
        wikipediaContentDAO.delete(url)
    } map (_ => ()) recover {
      case NonFatal(t) =>
        logger.error("Error while loading Wikipedia content.", t)
    }
  }
}
