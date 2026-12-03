package util.youtube

import model.SongCrawlField
import model.db.Song
import model.db.dao.ArtistDAO
import util.crawl.{AutoIfUnique, CrawlHelper}

import jakarta.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class YoutubeCrawler @Inject()(
  youtubeAPI: YoutubeAPI,
  artistDAO: ArtistDAO,
  crawlHelper: CrawlHelper
)(implicit ec: ExecutionContext) {

  def crawlSongVideo(song: Song): Future[Seq[String]] = {
    for {
      artist <- artistDAO.get(song.artistId)
      secondArtist <- Future.traverse(song.secondArtistId.toSeq)(artistDAO.get)
      artists = (Seq(artist) ++ secondArtist).map(_.name).distinct
      video <- youtubeAPI.findOfficialVideo(song.title, artists)
      values <- video match {
        case Some(foundVideo) =>
          crawlHelper.processSong(
            song = song,
            field = SongCrawlField.YoutubeVideoId,
            candidateValues = Seq(foundVideo.id),
            comment = s"YouTube search (${artists.mkString(", ")} - ${song.title})",
            strategy = AutoIfUnique
          ).map { _ =>
            Seq(s"youtubeVideoId=${foundVideo.id} (title=${foundVideo.title}; channel=${foundVideo.channelTitle})")
          }
        case None => Future.successful(Seq.empty)
      }
    } yield values
  }
}
