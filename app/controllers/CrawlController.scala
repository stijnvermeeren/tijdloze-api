package controllers

import play.api.mvc._
import util.crawl.CrawlManager

import jakarta.inject._

@Singleton
class CrawlController @Inject()(
  authenticateAdmin: AuthenticateAdmin,
  crawlManager: CrawlManager
) extends InjectedController {

  def status(id: String) = Action.andThen(authenticateAdmin) {
    crawlManager.status(id).map(Ok(_)).getOrElse(NotFound)
  }

  def cancel(id: String) = Action.andThen(authenticateAdmin) {
    crawlManager.cancel(id)
  }
}
