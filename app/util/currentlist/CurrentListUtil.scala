package util.currentlist

import org.apache.pekko.stream.scaladsl.{BroadcastHub, Flow, Keep, Sink, Source}
import org.apache.pekko.stream.{Materializer, OverflowStrategy}
import model.{AlbumId, ArtistId, SongId}
import model.api.{Album, Artist, Poll, Song}
import model.db.dao._
import play.api.Logger
import play.api.libs.json._

import jakarta.inject.{Inject, Singleton}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.ExecutionContext.Implicits.global

@Singleton
class CurrentListUtil @Inject()(
  listExitDAO: ListExitDAO,
  pollDAO: PollDAO
)(implicit mat: Materializer) {
  val logger = Logger(getClass)

  // Every message gets a sequence number, so that a new connection can tell which messages it already got as "last
  // message" and which ones the hub replays to it.
  private val (queue, source) = Source.queue[(Long, JsValue)](bufferSize = 10)
    .toMat(BroadcastHub.sink[(Long, JsValue)])(Keep.both).run()

  // A new BroadcastHub subscriber starts from the position of the slowest subscriber, so with many (slow) connections
  // it can be handed a growing backlog of old messages. Therefore, new connections ignore anything the hub replays,
  // and instead get only the last message (kept here), followed by the live messages.
  private val lastMessage = new AtomicReference[Option[(Long, JsValue)]](None)
  private val publicationLock = new AnyRef

  // Permanent subscriber, so that messages never pile up in the hub while nobody is connected.
  source.runWith(Sink.ignore)

  private object currentListQueue {
    def offer(message: JsValue): Unit = publicationLock.synchronized {
      val numbered = lastMessage.updateAndGet(previous => Some((previous.fold(0L)(_._1) + 1, message)))
      numbered.foreach(queue.offer)
    }
  }

  def currentListFlow() = {
    val messageSource = Source.lazySource { () =>
      val (lastSeq, last, subscribedSource) = publicationLock.synchronized {
        val (_, subscribedSource) = source
          // Buffersize of 4 allows for creating new artist, album, song + adding entry at the same time, without
          // immediately dropping any of those messages.
          .buffer(4, OverflowStrategy.dropHead)
          .preMaterialize()
        val (lastSeq, last) = lastMessage.get match {
          case Some((sequenceNr, message)) => (sequenceNr, List(message))
          case None => (0L, Nil)
        }
        (lastSeq, last, subscribedSource)
      }

      Source(last).concat(
        subscribedSource
          .filter { case (sequenceNr, _) => sequenceNr > lastSeq }
          .map { case (_, message) => message }
      )
    }

    Flow[JsValue]
      .via(Flow.fromSinkAndSource(
        Sink.ignore,
        messageSource
      ))
      .log("currentListFlow")
  }


  def updateSong(song: Song): Unit = {
    currentListQueue.offer(Json.toJson(SongUpdate(song)))
  }

  def deleteSong(songId: SongId): Unit = {
    currentListQueue.offer(Json.toJson(SongDelete(songId)))
  }

  def updateAlbum(album: Album): Unit = {
    currentListQueue.offer(Json.toJson(AlbumUpdate(album)))
  }

  def deleteAlbum(albumId: AlbumId): Unit = {
    currentListQueue.offer(Json.toJson(AlbumDelete(albumId)))
  }

  def updateArtist(artist: Artist): Unit = {
    currentListQueue.offer(Json.toJson(ArtistUpdate(artist)))
  }

  def deleteArtist(artistId: ArtistId): Unit = {
    currentListQueue.offer(Json.toJson(ArtistDelete(artistId)))
  }

  def updateEntry(year: Int, position: Int, songId: Option[SongId]): Unit = {
    currentListQueue.offer(Json.toJson(ListEntryUpdate(year, position, songId)))
  }

  def updateCurrentYear(year: Int): Unit = {
    val data = for {
      exits <- listExitDAO.getByYear(year)
    } yield CurrentYearUpdate(
      currentYear = year,
      exitSongIds = exits.map(_.songId)
    )

    data map { currentList =>
      currentListQueue.offer(Json.toJson(currentList))
    } recover {
      case e: Exception => logger.error(s"Error while loading list of year ${year}", e)
    }
  }

  def updateLatestPoll(): Unit = {
    pollDAO.getLatest() map {
      case Some((dbPoll, dbAnswers)) =>
        val apiPoll = Poll.fromDb(dbPoll, dbAnswers)
        currentListQueue.offer(Json.toJson(PollUpdate(apiPoll)))
      case None =>
        // No active poll
    }

  }
}
