package util.musicbrainz

import model.db.{Album, Artist, Song}
import model.{AlbumCrawlField, ArtistCrawlField, SongCrawlField}
import play.api.mvc._
import util.crawl.{AutoIfUnique, AutoOnlyForExistingValue, CrawlHelper, Strategy}

import jakarta.inject._
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class MusicbrainzCrawler @Inject()(
  musicbrainzAPI: MusicbrainzAPI,
  crawlHelper: CrawlHelper
)(implicit ec: ExecutionContext) extends InjectedController {

  private def values(fields: (String, Seq[String])*): Seq[String] =
    fields.flatMap { case (field, fieldValues) =>
      fieldValues.filter(_.trim.nonEmpty).map(value => s"$field=$value")
    }

  def crawlArtistDetails(artist: Artist) = {
    artist.musicbrainzId match {
      case Some(musicbrainzId) =>
        musicbrainzAPI.getArtist(musicbrainzId).flatMap {
          case Some(mbArtist) =>
            mbArtist.wikidataId match {
              case Some(wikidataId) =>
                crawlHelper.processArtist(
                  artist = artist,
                  field = ArtistCrawlField.WikidataId,
                  candidateValues = Seq(wikidataId),
                  comment = s"Musicbrainz details ($musicbrainzId)",
                  strategy = AutoIfUnique
                ).map(_ => values("wikidataId" -> Seq(wikidataId)))
              case None =>
                Future.successful(Seq.empty)
            }
          case None =>
            Future.successful(Seq.empty)
        }
      case None =>
        Future.successful(Seq.empty)
    }
  }

  def crawlAlbumDetails(album: Album, artist: Artist) = {
    album.musicbrainzId match {
      case Some(musicbrainzId) =>
        musicbrainzAPI.getReleaseGroup(musicbrainzId).flatMap {
          case Some(mbAlbum) =>
            val matchingArtist = mbAlbum.artists.find(_.name.toLowerCase == artist.name.toLowerCase)
            val onlyArtist = mbAlbum.artists.headOption.filter(_ => mbAlbum.artists.size == 1)
            val artistUpdate: Option[(MusicbrainzArtistAndId, Strategy)] =
              matchingArtist.map(mbArtist => (mbArtist, AutoIfUnique)) orElse
                onlyArtist.map(mbArtist => (mbArtist, AutoOnlyForExistingValue))

            for {
              _ <- mbAlbum.wikidataId match {
                case Some(wikidataId) =>
                  crawlHelper.processAlbum(
                    album = album,
                    field = AlbumCrawlField.WikidataId,
                    candidateValues = Seq(wikidataId),
                    comment = s"Musicbrainz details ($musicbrainzId)",
                    strategy = AutoIfUnique
                  )
                case None =>
                  Future.successful(())
              }
              _ <- artistUpdate match {
                case Some((mbArtist, strategy)) =>
                  crawlHelper.processArtist(
                    artist = artist,
                    field = ArtistCrawlField.MusicbrainzId,
                    candidateValues = Seq(mbArtist.id),
                    comment = s"Artist id from album ($musicbrainzId)",
                    strategy = strategy
                  )
                case None => Future.successful(())
              }
            } yield values(
              "wikidataId" -> mbAlbum.wikidataId.toSeq,
              "artistMusicbrainzId" -> artistUpdate.toSeq.map(_._1.id)
            )

          case None =>
            Future.successful(Seq.empty)
        }
      case None =>
        Future.successful(Seq.empty)
    }
  }

  def crawlSongDetails(song: Song) = {
    val recordingDetails = song.musicbrainzRecordingId match {
      case Some(musicbrainzId) =>
        musicbrainzAPI.getRecording(musicbrainzId).flatMap {
          case Some(mbRecording) =>
            crawlHelper.processSong(
              song = song,
              field = SongCrawlField.YoutubeVideoId,
              candidateValues = mbRecording.youtubeVideoIds,
              comment = s"Musicbrainz details ($musicbrainzId)",
              strategy = AutoIfUnique
            ).map(_ => values("youtubeVideoId" -> mbRecording.youtubeVideoIds))
          case None =>
            Future.successful(Seq.empty)
        }
      case None =>
        Future.successful(Seq.empty)
    }

    val workDetails = song.musicbrainzWorkId match {
      case Some(musicbrainzId) =>
        musicbrainzAPI.getWork(musicbrainzId).flatMap {
          case Some(mbWork) =>
            mbWork.wikidataId match {
              case Some(wikidataId) =>
                crawlHelper.processSong(
                  song = song,
                  field = SongCrawlField.WikidataId,
                  candidateValues = Seq(wikidataId),
                  comment = s"Musicbrainz details ($musicbrainzId)",
                  strategy = AutoIfUnique
                ).map(_ => values("wikidataId" -> Seq(wikidataId)))
              case None =>
                Future.successful(Seq.empty)
            }
          case None =>
            Future.successful(Seq.empty)
        }
      case None =>
        Future.successful(Seq.empty)
    }

    for {
      recordingValues <- recordingDetails
      workValues <- workDetails
    } yield recordingValues ++ workValues
  }
}
