package util

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import jakarta.inject.{Inject, Singleton}
import model.api.{ChatMessage, ChatSave, PublicUserInfo}
import model.db.dao.{ChatMessageDAO, ChatOnlineDAO, UserDAO}
import play.api.Logger
import play.api.libs.json._

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.control.NonFatal

@Singleton
class Chat @Inject() (
  chatMessageDAO: ChatMessageDAO,
  chatOnlineDAO: ChatOnlineDAO,
  userDAO: UserDAO
)(implicit mat: Materializer) {
  val logger = Logger(getClass)
  val lastMessagesSize: Int = 10

  private val chatPublisher = new BoundedPublisher[ChatMessage](initialHistory = lastMessagesSize, disconnectSlow = true)
  private val onlinePublisher = new BoundedPublisher[JsValue](initialHistory = 0, disconnectSlow = false, capacity = 1)

  def post(userId: String, message: String): Future[ChatMessage] = {
    saveOnlineStatus(userId)

    userDAO.get(userId) flatMap {
      case Some(user) if !user.isBlocked =>
        chatMessageDAO.save(userId, message) map { dbChatMessage =>
          // TODO: how to properly deal with nullable displayName in DB?
          val chatMessage = ChatMessage.fromDb(dbChatMessage, user.displayName.getOrElse(""))
          chatPublisher.offer(chatMessage)
          chatMessage
        }
      case Some(user) if user.isBlocked =>
        Future.failed(new Exception("User is blocked"))
      case _ =>
        Future.failed(new Exception("User not found"))
    }

  }

  def saveOnlineStatus(userId: String): Future[Unit] = {
    chatOnlineDAO.save(userId) recover {
      case e =>
        logger.error("Error while saving chat online status.", e)
    }
  }

  private def loadOnlineList(): Future[JsValue] = {
    chatOnlineDAO.list(maxAgeSeconds = 30) map { users =>
      Json.toJson(
        users map PublicUserInfo.fromDb
      )
    }
  }

  Source.tick(15.seconds, 15.seconds, ())
    .mapAsync(1) { _ =>
      loadOnlineList().map(Some(_)).recover {
        case NonFatal(e) =>
          logger.error("Error while loading the chat online list.", e)
          None
      }
    }
    .collect { case Some(users) => users }
    .runWith(Sink.foreach(onlinePublisher.offer))

  def chatFlow(userId: String): Flow[JsValue, JsValue, ?] = {
    val userSink = Flow[JsValue]
      .mapAsync(1){ body =>
        Json.fromJson[ChatSave](body).fold(
          errors => {
            Future.failed(new IllegalArgumentException(s"Invalid chat message: $errors"))
          },
          chatSave => {
            post(userId, chatSave.message)
          }
        )
      }
      .to(Sink.ignore)

    val initSource = Source
      .single(())
      .mapAsync(1) { _ =>
        saveOnlineStatus(userId) flatMap { _ =>
          loadOnlineList() map { users =>
            onlinePublisher.offer(users)
            users
          }
        }
      }

    val userSource = Source.lazySource { () =>
      val userOnlineSource = onlinePublisher.source.mapAsync(1) { message =>
        saveOnlineStatus(userId) map (_ => message)
      }
      chatPublisher.source.map(Json.toJson[ChatMessage]) merge userOnlineSource
    }

    Flow[JsValue]
      .via(Flow.fromSinkAndSourceCoupled(
        userSink,
        initSource.concat(userSource)
      ))
      .log("chatFlow")
  }
}
