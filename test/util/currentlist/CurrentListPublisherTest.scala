package util.currentlist

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{Attributes, Inlet, SinkShape, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.stage.{GraphStageLogic, GraphStageWithMaterializedValue, InHandler}
import org.junit.Assert.assertEquals
import org.junit.{After, Before, Test}
import play.api.libs.json.{JsNumber, JsValue}

import scala.compiletime.uninitialized
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*

class CurrentListPublisherTest {
  private var system: ActorSystem = uninitialized

  @Before def setUp(): Unit = {
    system = ActorSystem("current-list-publisher-test")
  }

  @After def tearDown(): Unit = {
    Await.result(system.terminate(), 10.seconds)
  }

  private class ManualSink extends GraphStageWithMaterializedValue[SinkShape[JsValue], () => Future[JsValue]] {
    private val in = Inlet[JsValue]("ManualSink.in")
    override val shape = SinkShape(in)

    override def createLogicAndMaterializedValue(
      inheritedAttributes: Attributes
    ): (GraphStageLogic, () => Future[JsValue]) = {
      class ManualSinkLogic extends GraphStageLogic(shape) with InHandler {
        private var pending: Promise[JsValue] = uninitialized
        val request = getAsyncCallback[Promise[JsValue]] { promise =>
          pending = promise
          pull(in)
        }

        override def onPush(): Unit = pending.success(grab(in))
        setHandler(in, this)
      }
      val logic = new ManualSinkLogic

      (logic, () => {
        val result = Promise[JsValue]()
        logic.request.invoke(result)
        result.future
      })
    }
  }

  private def subscribe(publisher: CurrentListPublisher): () => Future[JsValue] =
    publisher.source.runWith(Sink.fromGraph(new ManualSink))(using SystemMaterializer(system).materializer)

  private def next(request: () => Future[JsValue]): JsValue =
    Await.result(request(), 5.seconds)

  @Test def updateDuringSubscriptionIsSnapshotOrLive(): Unit = {
    for (_ <- 1 to 100) {
      val publisher = new CurrentListPublisher
      publisher.offer(JsNumber(0))
      val request = subscribe(publisher)
      publisher.offer(JsNumber(1))

      val first = next(request)
      if (first == JsNumber(0)) assertEquals(JsNumber(1), next(request))
      else assertEquals(JsNumber(1), first)
      publisher.offer(JsNumber(2))
      assertEquals(JsNumber(2), next(request))
    }
  }

  @Test def subscribersReceiveSnapshotAndSubsequentUpdatesIndependently(): Unit = {
    val publisher = new CurrentListPublisher
    publisher.offer(JsNumber(1))
    val first = subscribe(publisher)
    assertEquals(JsNumber(1), next(first))

    publisher.offer(JsNumber(2))
    val second = subscribe(publisher)
    assertEquals(JsNumber(2), next(second))
    assertEquals(JsNumber(2), next(first))

    publisher.offer(JsNumber(3))
    assertEquals(JsNumber(3), next(first))
    assertEquals(JsNumber(3), next(second))
  }

  @Test def subscriberWithoutSnapshotReceivesFirstUpdate(): Unit = {
    val publisher = new CurrentListPublisher
    val request = subscribe(publisher)
    val first = request()
    publisher.offer(JsNumber(1))
    assertEquals(JsNumber(1), Await.result(first, 5.seconds))
  }

  @Test def slowSubscriberKeepsLatestFourUpdates(): Unit = {
    val publisher = new CurrentListPublisher
    publisher.offer(JsNumber(0))
    val request = subscribe(publisher)
    assertEquals(JsNumber(0), next(request))

    (1 to 6).foreach(i => publisher.offer(JsNumber(i)))
    (3 to 6).foreach(i => assertEquals(JsNumber(i), next(request)))
  }
}
