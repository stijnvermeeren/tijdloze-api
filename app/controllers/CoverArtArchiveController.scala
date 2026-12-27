package controllers

import model.AlbumCrawlField
import model.db.dao.AlbumDAO
import play.api.Logger
import play.api.mvc._
import util.FutureUtil
import util.coverartarchive.CoverArtArchiveAPI
import util.crawl.{AutoIfUnique, CrawlHelper}

import jakarta.inject._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

@Singleton
class CoverArtArchiveController @Inject()(
  coverArtArchiveAPI: CoverArtArchiveAPI,
  albumDAO: AlbumDAO,
  crawlHelper: CrawlHelper,
  dataCache: DataCache
)(implicit ec: ExecutionContext) extends InjectedController {

  private val logger = Logger(getClass)

  def crawlAlbums() = {
    Action.async { implicit request =>
      albumDAO.getAll().flatMap{ albums =>
        val albumsWithMusicbrainzId = albums.flatMap { album =>
          album.musicbrainzId.map(musicbrainzId => (album, musicbrainzId))
        }
        FutureUtil.traverseSequentially(albumsWithMusicbrainzId) { case (album, musicbrainzId) =>
          coverArtArchiveAPI.searchAlbum(musicbrainzId).recover {
            case NonFatal(error) =>
              logger.error(
                s"Cover service failed for album ${album.id} (MusicBrainz release group $musicbrainzId); continuing crawl",
                error
              )
              None
          } flatMap {
            case Some(coverName) =>
              for {
                _ <- crawlHelper.processAlbum(
                  album = album,
                  field = AlbumCrawlField.Cover,
                  candidateValues = Seq(coverName),
                  comment = s"CoverArtArchive search ($musicbrainzId)",
                  strategy = AutoIfUnique
                )
              } yield Thread.sleep(1000)
            case None =>
              Thread.sleep(1000)
              Future.successful(())
          }
        }
      } map { _ =>
        dataCache.CoreDataCache.reload()
        Ok
      }
    }
  }
}
