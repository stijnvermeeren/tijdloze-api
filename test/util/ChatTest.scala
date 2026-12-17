package util

import com.typesafe.config.ConfigFactory
import model.ChatMessageId
import model.db.{ChatMessage, User}
import model.db.dao.{ChatMessageDAO, ChatOnlineDAO, UserDAO}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{OverflowStrategy, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.{Keep, Sink, SinkQueueWithCancel, Source}
import org.junit.Assert.{assertEquals, assertTrue, fail}
import org.junit.{After, Before, Test}
import play.api.db.slick.DatabaseConfigProvider
import play.api.libs.json.{JsArray, JsValue, Json}
import slick.basic.{BasicProfile, DatabaseConfig}
import slick.jdbc.JdbcProfile

import java.util.concurrent.atomic.AtomicInteger
import scala.compiletime.uninitialized
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*

class ChatTest {
  private var system: ActorSystem = uninitialized

  @Before def setUp(): Unit = system = ActorSystem("chat-stream-test")
  @After def tearDown(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    dbConfig.db.close()
  }

  private val config = ConfigFactory.parseString("""
    testdb {
      profile = "slick.jdbc.PostgresProfile$"
      db {
        connectionPool = disabled
        driver = "org.postgresql.Driver"
        url = "jdbc:postgresql://localhost/unused"
      }
    }
  """)
  private val dbConfig = DatabaseConfig.forConfig[JdbcProfile]("testdb", config)
  private val provider = new DatabaseConfigProvider {
    override def get[P <: BasicProfile]: DatabaseConfig[P] = dbConfig.asInstanceOf[DatabaseConfig[P]]
  }

  private def createChat(): Chat = {
    val user = User(id = "user", displayName = Some("User"))
    val ids = new AtomicInteger()
    val userDAO = new UserDAO(provider) {
      override def get(id: String): Future[Option[User]] = Future.successful(Some(user))
    }
    val onlineDAO = new ChatOnlineDAO(provider) {
      override def save(userId: String): Future[Unit] = Future.successful(())
      override def list(maxAgeSeconds: Int): Future[Seq[User]] = Future.successful(Seq(user))
    }
    val messageDAO = new ChatMessageDAO(provider) {
      override def save(userId: String, message: String): Future[ChatMessage] =
        Future.successful(ChatMessage(id = ChatMessageId(ids.incrementAndGet()), userId = userId, message = message))
    }
    new Chat(messageDAO, onlineDAO, userDAO)(using SystemMaterializer(system).materializer)
  }

  private def connect(chat: Chat) =
    Source.queue[JsValue](10, OverflowStrategy.backpressure)
      .via(chat.chatFlow("user"))
      .toMat(Sink.queue[JsValue]())(Keep.both)
      .run()(using SystemMaterializer(system).materializer)

  private def nextMessage(output: SinkQueueWithCancel[JsValue]): String = {
    val value = Await.result(output.pull(), 5.seconds).get
    value match {
      case _: JsArray => nextMessage(output)
      case _ => (value \ "message").as[String]
    }
  }

  @Test def replayLiveMessagesAndProducerFailureAreIsolated(): Unit = {
    val chat = createChat()
    (1 to 3).foreach(i => Await.result(chat.post("user", s"message $i"), 5.seconds))

    val (input, output) = connect(chat)
    assertTrue(Await.result(output.pull(), 5.seconds).get.isInstanceOf[JsArray])
    (1 to 3).foreach { i =>
      assertEquals(s"message $i", nextMessage(output))
    }
    Await.result(input.offer(Json.obj("message" -> "live")), 5.seconds)
    assertEquals("live", nextMessage(output))

    val (_, secondOutput) = connect(chat)
    assertTrue(Await.result(secondOutput.pull(), 5.seconds).get.isInstanceOf[JsArray])
    Seq("message 1", "message 2", "message 3", "live").foreach { expected =>
      assertEquals(expected, nextMessage(secondOutput))
    }

    Await.result(input.offer(Json.obj("invalid" -> true)), 5.seconds)
    try {
      nextMessage(output)
      fail("Invalid input should close the connection with an error")
    } catch {
      case _: IllegalArgumentException => ()
    }

    Await.result(chat.post("user", "after failure"), 5.seconds)
    assertEquals("after failure", nextMessage(secondOutput))
  }

  @Test def stalledChatConnectionFailsAndCanReconnect(): Unit = {
    val chat = createChat()
    val (finished, output) = Source.maybe[JsValue]
      .via(chat.chatFlow("user"))
      .watchTermination()(Keep.right)
      .toMat(Sink.queue[JsValue]())(Keep.both)
      .run()(using SystemMaterializer(system).materializer)

    assertTrue(Await.result(output.pull(), 5.seconds).get.isInstanceOf[JsArray])
    Await.result(chat.post("user", "baseline"), 5.seconds)
    assertEquals("baseline", nextMessage(output))
    (1 to 150).foreach(i => Await.result(chat.post("user", s"message $i"), 5.seconds))
    val error = Await.result(finished.failed, 5.seconds)
    assertTrue(error.getMessage.contains("fell behind"))

    val (_, reconnected) = connect(chat)
    assertTrue(Await.result(reconnected.pull(), 5.seconds).get.isInstanceOf[JsArray])
    (141 to 150).foreach(i => assertEquals(s"message $i", nextMessage(reconnected)))
  }
}
