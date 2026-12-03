package controllers

import model.AlbumCrawlField
import model.db.dao.{AlbumDAO, ArtistDAO, MBDataDAO, SongDAO}
import play.api.mvc._
import _root_.util.crawl.{AutoIfUnique, CrawlHelper, CrawlManager}
import util.musicbrainz.{MusicbrainzAPI, MusicbrainzCrawler}

import jakarta.inject._
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class MusicbrainzController @Inject()(
  authenticateAdmin: AuthenticateAdmin,
  musicbrainzAPI: MusicbrainzAPI,
  albumDAO: AlbumDAO,
  artistDAO: ArtistDAO,
  songDAO: SongDAO,
  crawlHelper: CrawlHelper,
  mbDataDAO: MBDataDAO,
  musicbrainzCrawler: MusicbrainzCrawler,
  crawlManager: CrawlManager
)(implicit ec: ExecutionContext) extends InjectedController {

  def getCrawlStatus(id: String) = Action {
    crawlManager.status(id).map(Ok(_)).getOrElse(NotFound)
  }

  def crawlArtistDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("artist-details", "musicbrainz:artist-details")(artistDAO.getAll())(
        musicbrainzCrawler.crawlArtistDetails,
        artist => artist.name
      ))
    }
  }

  def crawlAlbumDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("album-details", "musicbrainz:album-details")(albumDAO.getAll())(
        album =>
          artistDAO.get(album.artistId) flatMap { artist =>
            musicbrainzCrawler.crawlAlbumDetails(album, artist)
          },
        album => album.title
      ))
    }
  }

  def crawlSongDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("song-details", "musicbrainz:song-details")(songDAO.getAll())(
        musicbrainzCrawler.crawlSongDetails,
        song => song.title
      ))
    }
  }

  def crawlAlbums() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("albums", "musicbrainz:albums")(albumDAO.getAll())(
        album =>
          artistDAO.get(album.artistId) flatMap { artist =>
            musicbrainzAPI.searchAlbum(album, artist) flatMap { releaseGroups =>
              for {
                _ <- crawlHelper.processAlbum(
                  album = album,
                  field = AlbumCrawlField.MusicbrainzId,
                  candidateValues = releaseGroups.map(_.id),
                  comment = s"Musicbrainz search (${artist.musicbrainzId.getOrElse(artist.name)})",
                  strategy = AutoIfUnique
                )
              } yield {
                Thread.sleep(1000)
                releaseGroups.map(releaseGroup => s"musicbrainzId=${releaseGroup.id} (${releaseGroup.title})")
              }
            }
          },
        album => album.title
      ))
    }
  }


  def find() = {
    Action.async { implicit request =>
      (request.getQueryString("artist"), request.getQueryString("title")) match {
        case (Some(artist), Some(title)) =>
          for {
            matchingRow <- mbDataDAO.searchArtistTitle(artist, title)
          } yield {
            Ok(matchingRow.toString)
          }
        case _ =>
          Future.successful(BadRequest)
      }
    }
  }
}
