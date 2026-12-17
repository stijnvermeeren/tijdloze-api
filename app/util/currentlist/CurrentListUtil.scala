package util.currentlist

import org.apache.pekko.stream.scaladsl.{Flow, Sink}
import org.apache.pekko.stream.Materializer
import model.{AlbumId, ArtistId, SongId}
import model.api.{Album, Artist, Poll, Song}
import model.db.dao._
import play.api.Logger
import play.api.libs.json._
import _root_.util.BoundedPublisher

import jakarta.inject.{Inject, Singleton}
import scala.concurrent.ExecutionContext.Implicits.global

@Singleton
class CurrentListUtil @Inject()(
  listExitDAO: ListExitDAO,
  pollDAO: PollDAO
)(implicit mat: Materializer) {
  val logger = Logger(getClass)

  private val publisher = new BoundedPublisher[JsValue](initialHistory = 4, disconnectSlow = false)

  def currentListFlow() = Flow[JsValue]
    .via(Flow.fromSinkAndSource(
      Sink.ignore,
      publisher.source
    ))
    .log("currentListFlow")


  def updateSong(song: Song): Unit = {
    publisher.offer(Json.toJson(SongUpdate(song)))
  }

  def deleteSong(songId: SongId): Unit = {
    publisher.offer(Json.toJson(SongDelete(songId)))
  }

  def updateAlbum(album: Album): Unit = {
    publisher.offer(Json.toJson(AlbumUpdate(album)))
  }

  def deleteAlbum(albumId: AlbumId): Unit = {
    publisher.offer(Json.toJson(AlbumDelete(albumId)))
  }

  def updateArtist(artist: Artist): Unit = {
    publisher.offer(Json.toJson(ArtistUpdate(artist)))
  }

  def deleteArtist(artistId: ArtistId): Unit = {
    publisher.offer(Json.toJson(ArtistDelete(artistId)))
  }

  def updateEntry(year: Int, position: Int, songId: Option[SongId]): Unit = {
    publisher.offer(Json.toJson(ListEntryUpdate(year, position, songId)))
  }

  def updateCurrentYear(year: Int): Unit = {
    val data = for {
      exits <- listExitDAO.getByYear(year)
    } yield CurrentYearUpdate(
      currentYear = year,
      exitSongIds = exits.map(_.songId)
    )

    data map { currentList =>
      publisher.offer(Json.toJson(currentList))
    } recover {
      case e: Exception => logger.error(s"Error while loading list of year ${year}", e)
    }
  }

  def updateLatestPoll(): Unit = {
    pollDAO.getLatest() map {
      case Some((dbPoll, dbAnswers)) =>
        val apiPoll = Poll.fromDb(dbPoll, dbAnswers)
        publisher.offer(Json.toJson(PollUpdate(apiPoll)))
      case None =>
        // No active poll
    }

  }
}
