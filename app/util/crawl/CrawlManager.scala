package util.crawl

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import play.api.Logger
import play.api.libs.json._
import play.api.mvc.Result
import play.api.mvc.Results._

import jakarta.inject._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import java.util.UUID

@Singleton
class CrawlManager @Inject()(actorSystem: ActorSystem)(implicit ec: ExecutionContext) {
  private case class CrawlStatus(
    id: String,
    crawlType: String,
    status: String,
    completed: Int,
    total: Int,
    logs: Vector[String]
  )

  private val logger = Logger(getClass)
  private val crawlStatuses = scala.collection.mutable.Map.empty[String, CrawlStatus]
  private val activeCrawls = scala.collection.mutable.Map.empty[String, String]

  def startCrawl[A](
    crawlType: String,
    lockKey: String
  )(
    items: => Future[Seq[A]]
  )(
    action: A => Future[Seq[String]],
    describe: A => String
  ): Result = {
    val id = UUID.randomUUID().toString
    val started = synchronized {
      activeCrawls.get(lockKey) match {
        case Some(activeId) => Left(activeId)
        case None =>
          activeCrawls.update(lockKey, id)
          crawlStatuses.update(id, CrawlStatus(id, crawlType, "running", 0, 0, Vector.empty))
          Right(())
      }
    }

    started match {
      case Left(activeId) =>
        Conflict(Json.obj("status" -> "running", "crawlId" -> activeId))
      case Right(_) =>
        logCrawl(id, s"Started $crawlType crawl")
        runCrawl(id, lockKey, crawlType, items)(action, describe)
        Accepted(Json.obj("id" -> id, "type" -> crawlType, "status" -> "running"))
    }
  }

  def status(id: String): Option[JsObject] = synchronized {
    crawlStatuses.get(id).map { status =>
      Json.obj(
        "id" -> status.id,
        "type" -> status.crawlType,
        "status" -> status.status,
        "completed" -> status.completed,
        "total" -> status.total,
        "logs" -> Json.toJson(status.logs)
      )
    }
  }

  private def runCrawl[A](
    id: String,
    lockKey: String,
    crawlType: String,
    items: => Future[Seq[A]]
  )(
    action: A => Future[Seq[String]],
    describe: A => String
  ): Unit = {
    Future.successful(()).flatMap(_ => items).flatMap { allItems =>
      updateCrawl(id)(_.copy(total = allItems.size))
      logCrawl(id, s"Found ${allItems.size} items")
      _root_.util.FutureUtil.traverseSequentially(allItems.zipWithIndex) { case (item, index) =>
        val label = describe(item)
        logCrawl(id, s"Processing ${index + 1}/${allItems.size}: $label")
        action(item).map { values =>
          val nonEmptyValues = values.filter(_.trim.nonEmpty)
          if (nonEmptyValues.nonEmpty) {
            logCrawl(id, s"Crawled values for $label: ${nonEmptyValues.mkString(", ")}")
          }
        }.recoverWith {
          case NonFatal(error) =>
            val message = Option(error.getMessage).getOrElse(error.toString)
            logger.error(s"[$id] Failed $label: $message")
            logCrawl(id, s"Failed $label: $message; continuing in 5 seconds")
            after(5.seconds, actorSystem.scheduler)(Future.successful(()))
        }.map { _ =>
          updateCrawl(id)(state => state.copy(completed = state.completed + 1))
        }
      }
    }.map { _ =>
      logCrawl(id, s"Completed $crawlType crawl")
      finishCrawl(id, lockKey, "completed")
    }.recover {
      case NonFatal(error) =>
        val message = Option(error.getMessage).getOrElse(error.toString)
        logger.error(s"[$id] Crawl failed: $message")
        logCrawl(id, s"Crawl failed: $message")
        finishCrawl(id, lockKey, "failed")
    }
  }

  private def updateCrawl(id: String)(update: CrawlStatus => CrawlStatus): Unit = synchronized {
    crawlStatuses.get(id).foreach(status => crawlStatuses.update(id, update(status)))
  }

  private def logCrawl(id: String, message: String): Unit = {
    logger.info(s"[$id] $message")
    updateCrawl(id)(status => status.copy(logs = status.logs :+ message))
  }

  private def finishCrawl(id: String, lockKey: String, status: String): Unit = synchronized {
    updateCrawl(id)(_.copy(status = status))
    activeCrawls.get(lockKey).filter(_ == id).foreach(_ => activeCrawls.remove(lockKey))
  }
}
