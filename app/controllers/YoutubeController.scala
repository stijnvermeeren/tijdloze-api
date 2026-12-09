package controllers

import model.db.dao.SongDAO
import play.api.mvc._
import util.crawl.CrawlManager
import util.youtube.{YoutubeAPI, YoutubeCrawler}

import jakarta.inject._
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class YoutubeController @Inject()(
  authenticateAdmin: AuthenticateAdmin,
  songDAO: SongDAO,
  youtubeAPI: YoutubeAPI,
  youtubeCrawler: YoutubeCrawler,
  crawlManager: CrawlManager
)(implicit ec: ExecutionContext) extends InjectedController {

  def crawlSongVideos() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("song-videos", "youtube:song-videos") {
        youtubeAPI.ensureReady().flatMap(_ => songDAO.getAll().map(_.filter(_.youtubeVideoId.isEmpty)))
      }(
        youtubeCrawler.crawlSongVideo,
        song => song.title
      ))
    }
  }
}
