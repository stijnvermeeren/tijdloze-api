package util.crawl

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import play.api.Logger
import play.api.libs.json._
import play.api.mvc.Result
import play.api.mvc.Results._

import jakarta.inject._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, Promise}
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
    logs: Vector[String],
    cancellation: Promise[Unit]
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
          crawlStatuses.update(id, CrawlStatus(id, crawlType, "running", 0, 0, Vector.empty, Promise[Unit]()))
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

  def cancel(id: String): Result = {
    val (result, cancellation, logMessage) = synchronized {
      crawlStatuses.get(id) match {
        case None =>
          (NotFound, None, None)
        case Some(status) if status.status == "running" =>
          val message = "Cancellation requested"
          crawlStatuses.update(id, status.copy(status = "cancelling", logs = status.logs :+ message))
          (Accepted(Json.obj("id" -> id, "status" -> "cancelling")), Some(status.cancellation), Some(message))
        case Some(status) if status.status == "cancelling" =>
          (Accepted(Json.obj("id" -> id, "status" -> "cancelling")), None, None)
        case Some(status) =>
          (Conflict(Json.obj("id" -> id, "status" -> status.status)), None, None)
      }
    }

    logMessage.foreach(message => logger.info(s"[$id] $message"))
    cancellation.foreach(_.trySuccess(()))
    result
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
      processItems(id, allItems, action, describe)
    }.map { _ =>
      synchronized {
        val status = if (isCancellationRequested(id)) "cancelled" else "completed"
        logCrawl(id, s"${status.capitalize} $crawlType crawl")
        finishCrawl(id, lockKey, status)
      }
    }.recover {
      case NonFatal(error) =>
        val message = Option(error.getMessage).getOrElse(error.toString)
        logger.error(s"[$id] Crawl failed: $message")
        logCrawl(id, s"Crawl failed: $message")
        finishCrawl(id, lockKey, "failed")
    }
  }

  private def processItems[A](
    id: String,
    items: Seq[A],
    action: A => Future[Seq[String]],
    describe: A => String,
    index: Int = 0
  ): Future[Unit] = {
    if (index >= items.size || isCancellationRequested(id)) {
      Future.successful(())
    } else {
      val item = items(index)
      val label = describe(item)
      logCrawl(id, s"Processing ${index + 1}/${items.size}: $label")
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
          Future.firstCompletedOf(Seq(
            after(5.seconds, actorSystem.scheduler)(Future.successful(())),
            cancellationSignal(id)
          ))
      }.flatMap { _ =>
        updateCrawl(id)(state => state.copy(completed = state.completed + 1))
        processItems(id, items, action, describe, index + 1)
      }
    }
  }

  private def isCancellationRequested(id: String): Boolean = synchronized {
    crawlStatuses.get(id).exists(_.status == "cancelling")
  }

  private def cancellationSignal(id: String): Future[Unit] = synchronized {
    crawlStatuses(id).cancellation.future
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
