package util.currentlist

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{Attributes, Inlet, SinkShape, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.stream.stage.{GraphStageLogic, GraphStageWithMaterializedValue, InHandler}
import org.junit.Assert.assertEquals
import org.junit.{After, Before, Test}
import play.api.libs.json.{JsNumber, JsValue, Json}
import util.BoundedPublisher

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
    override val shape: SinkShape[JsValue] = SinkShape(in)

    override def createLogicAndMaterializedValue(
      inheritedAttributes: Attributes
    ): (GraphStageLogic, () => Future[JsValue]) = {
      class Logic extends GraphStageLogic(shape) with InHandler {
        private var pending: Promise[JsValue] = uninitialized
        val request = getAsyncCallback[Promise[JsValue]] { promise =>
          pending = promise
          pull(in)
        }

        override def onPush(): Unit = pending.success(grab(in))
        setHandler(in, this)
      }
      val logic = new Logic
      (logic, () => {
        val result = Promise[JsValue]()
        logic.request.invoke(result)
        result.future
      })
    }
  }

  private def subscribe(publisher: BoundedPublisher[JsValue]): () => Future[JsValue] =
    publisher.source.runWith(Sink.fromGraph(new ManualSink))(using SystemMaterializer(system).materializer)

  private def next(request: () => Future[JsValue]): JsValue =
    Await.result(request(), 5.seconds)

  @Test def newSubscriberGetsLatestThenLiveUpdates(): Unit = {
    val publisher = new BoundedPublisher[JsValue](initialHistory = 1, disconnectSlow = false)
    (1 to 100).foreach(i => publisher.offer(JsNumber(i)))
    val first = subscribe(publisher)
    assertEquals(JsNumber(100), next(first))

    val pending = first()
    publisher.offer(JsNumber(101))
    assertEquals(JsNumber(101), Await.result(pending, 5.seconds))

    val second = subscribe(publisher)
    assertEquals(JsNumber(101), next(second))
    publisher.offer(JsNumber(102))
    assertEquals(JsNumber(102), next(first))
    assertEquals(JsNumber(102), next(second))
  }

  @Test def subscriberWaitsForFirstMessage(): Unit = {
    val publisher = new BoundedPublisher[JsValue](initialHistory = 1, disconnectSlow = false)
    val request = subscribe(publisher)
    val pending = request()
    publisher.offer(JsNumber(1))
    assertEquals(JsNumber(1), Await.result(pending, 5.seconds))
  }

  @Test def slowSubscribersOnlyRetainLastTenUpdates(): Unit = {
    val publisher = new BoundedPublisher[JsValue](initialHistory = 1, disconnectSlow = false)
    publisher.offer(JsNumber(0))
    val slow = subscribe(publisher)
    assertEquals(JsNumber(0), next(slow))
    val otherSlow = subscribe(publisher)
    assertEquals(JsNumber(0), next(otherSlow))
    val fast = subscribe(publisher)
    assertEquals(JsNumber(0), next(fast))

    (1 to 150).foreach { i =>
      publisher.offer(JsNumber(i))
      assertEquals(JsNumber(i), next(fast))
    }
    val newcomer = subscribe(publisher)
    assertEquals(JsNumber(150), next(newcomer))
    (141 to 150).foreach(i => assertEquals(JsNumber(i), next(slow)))
    (141 to 150).foreach(i => assertEquals(JsNumber(i), next(otherSlow)))

    val pending = slow()
    publisher.offer(JsNumber(151))
    assertEquals(JsNumber(151), Await.result(pending, 5.seconds))
  }

  @Test def firstPullUsesLatestMessageAfterStalling(): Unit = {
    val publisher = new BoundedPublisher[JsValue](initialHistory = 1, disconnectSlow = false)
    publisher.offer(JsNumber(0))
    val request = subscribe(publisher)
    (1 to 150).foreach(i => publisher.offer(JsNumber(i)))
    assertEquals(JsNumber(150), next(request))
  }

  @Test def currentListFlowReplaysLatestAndContinuesLive(): Unit = {
    val materializer = SystemMaterializer(system).materializer
    val currentList = new CurrentListUtil(null, null)(using materializer)
    (1 to 25).foreach(i => currentList.updateEntry(2026, i, None))
    val request = Source.maybe[JsValue]
      .via(currentList.currentListFlow())
      .runWith(Sink.fromGraph(new ManualSink))(using materializer)

    (22 to 25).foreach { i =>
      assertEquals(Json.toJson(ListEntryUpdate(2026, i, None)), next(request))
    }
    currentList.updateEntry(2026, 26, None)
    assertEquals(Json.toJson(ListEntryUpdate(2026, 26, None)), next(request))
    (27 to 176).foreach(i => currentList.updateEntry(2026, i, None))
    (167 to 176).foreach { i =>
      assertEquals(Json.toJson(ListEntryUpdate(2026, i, None)), next(request))
    }
    val pending = request()
    currentList.updateEntry(2026, 177, None)
    assertEquals(Json.toJson(ListEntryUpdate(2026, 177, None)), Await.result(pending, 5.seconds))
  }

  @Test def publicationDuringSubscriptionIsNotLost(): Unit = {
    for (_ <- 1 to 100) {
      val publisher = new BoundedPublisher[JsValue](initialHistory = 1, disconnectSlow = false)
      publisher.offer(JsNumber(0))
      val request = subscribe(publisher)
      publisher.offer(JsNumber(1))
      assertEquals(JsNumber(1), next(request))
      publisher.offer(JsNumber(2))
      assertEquals(JsNumber(2), next(request))
    }
  }
}
