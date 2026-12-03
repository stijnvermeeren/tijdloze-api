package controllers

import model.ArtistCrawlField
import model.db.dao.{AlbumDAO, ArtistDAO, SongDAO}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import play.api.libs.json._
import play.api.mvc._
import _root_.util.crawl.{AutoIfUnique, CrawlHelper, CrawlManager}
import _root_.util.wikidata.{WikidataAPI, WikidataCrawler}

import jakarta.inject._
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class WikidataController @Inject()(
  authenticateAdmin: AuthenticateAdmin,
  wikidataAPI: WikidataAPI,
  artistDAO: ArtistDAO,
  albumDAO: AlbumDAO,
  songDAO: SongDAO,
  crawlHelper: CrawlHelper,
  wikidataCrawler: WikidataCrawler,
  actorSystem: ActorSystem,
  crawlManager: CrawlManager
)(implicit ec: ExecutionContext) extends InjectedController {

  def getCrawlStatus(id: String) = Action {
    crawlManager.status(id).map(Ok(_)).getOrElse(NotFound)
  }

  def crawlArtistsFromSpotify() = {
    Action.async { implicit request =>
      Future.successful(crawlManager.startCrawl("artists-spotify", "wikidata:artists-spotify") {
        artistDAO.getAll().map(_.flatMap(artist => artist.spotifyId.map(spotifyId => (artist, spotifyId))))
      }(
        { case (artist, spotifyId) =>
          wikidataAPI.findBySpotifyId(spotifyId).flatMap { wikidataIds =>
            crawlHelper.processArtist(
              artist = artist,
              field = ArtistCrawlField.WikidataId,
              candidateValues = wikidataIds,
              comment = s"Spotify id ($spotifyId)",
              strategy = AutoIfUnique
            ).flatMap { _ =>
              after(1.second, actorSystem.scheduler)(Future.successful(wikidataIds.map(id => s"wikidataId=$id")))
            }
          }
        },
        { case (artist, _) => artist.name }
      ))
    }
  }

  def crawlArtistDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("artist-details", "wikidata:artist-details")(artistDAO.getAll())(
        wikidataCrawler.crawlArtistDetails,
        artist => artist.name
      ))
    }
  }

  def crawlAlbumDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("album-details", "wikidata:album-details")(albumDAO.getAll())(
        wikidataCrawler.crawlAlbumDetails,
        album => album.title
      ))
    }
  }

  def crawlSongDetails() = {
    Action.andThen(authenticateAdmin).async { implicit request =>
      Future.successful(crawlManager.startCrawl("song-details", "wikidata:song-details")(songDAO.getAll())(
        wikidataCrawler.crawlSongDetails,
        song => song.title
      ))
    }
  }
}
