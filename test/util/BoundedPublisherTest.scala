package util

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{Attributes, Inlet, SinkShape, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.stage.{GraphStageLogic, GraphStageWithMaterializedValue, InHandler}
import org.junit.Assert.{assertEquals, assertTrue}
import org.junit.{After, Before, Test}

import scala.compiletime.uninitialized
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*

class BoundedPublisherTest {
  private var system: ActorSystem = uninitialized

  @Before def setUp(): Unit = system = ActorSystem("bounded-publisher-test")
  @After def tearDown(): Unit = Await.result(system.terminate(), 10.seconds)

  private class ManualSink extends GraphStageWithMaterializedValue[SinkShape[Int], (() => Future[Int], Future[Throwable])] {
    private val in = Inlet[Int]("ManualSink.in")
    override val shape: SinkShape[Int] = SinkShape(in)

    override def createLogicAndMaterializedValue(
      inheritedAttributes: Attributes
    ): (GraphStageLogic, (() => Future[Int], Future[Throwable])) = {
      val failed = Promise[Throwable]()
      class Logic extends GraphStageLogic(shape) with InHandler {
        private var pending: Promise[Int] = uninitialized
        val request = getAsyncCallback[Promise[Int]] { promise =>
          pending = promise
          pull(in)
        }
        override def onPush(): Unit = pending.success(grab(in))
        override def onUpstreamFailure(error: Throwable): Unit = {
          failed.trySuccess(error)
          if (pending != null) pending.tryFailure(error)
          super.onUpstreamFailure(error)
        }
        setHandler(in, this)
      }
      val logic = new Logic
      (logic, (() => {
        val result = Promise[Int]()
        logic.request.invoke(result)
        result.future
      }, failed.future))
    }
  }

  private def subscribe(publisher: BoundedPublisher[Int]): (() => Future[Int], Future[Throwable]) =
    publisher.source.runWith(Sink.fromGraph(new ManualSink))(using SystemMaterializer(system).materializer)

  private def next(request: () => Future[Int]): Int = Await.result(request(), 5.seconds)

  @Test def historyAndLiveMessagesAreOrderedWithoutDuplicates(): Unit = {
    val publisher = new BoundedPublisher[Int](initialHistory = 10, disconnectSlow = true)
    (1 to 12).foreach(publisher.offer)
    val (request, _) = subscribe(publisher)
    assertEquals(3, next(request))
    publisher.offer(13)
    (4 to 13).foreach(i => assertEquals(i, next(request)))
    val pending = request()
    publisher.offer(14)
    assertEquals(14, Await.result(pending, 5.seconds))
  }

  @Test def stalledClientIsDisconnectedWithoutBlockingOtherClients(): Unit = {
    val publisher = new BoundedPublisher[Int](initialHistory = 10, disconnectSlow = true)
    publisher.offer(0)
    val (slow, failed) = subscribe(publisher)
    val (fast, _) = subscribe(publisher)
    assertEquals(0, next(slow))
    assertEquals(0, next(fast))
    (1 to 11).foreach { i =>
      publisher.offer(i)
      assertEquals(i, next(fast))
    }
    val error = Await.result(failed, 5.seconds)
    assertTrue(error.getMessage.contains("fell behind"))
    publisher.offer(12)
    assertEquals(12, next(fast))

    val (reconnected, _) = subscribe(publisher)
    (3 to 12).foreach(i => assertEquals(i, next(reconnected)))
  }

  @Test def emptyHistoryWaitsForFirstMessage(): Unit = {
    val publisher = new BoundedPublisher[Int](initialHistory = 10, disconnectSlow = true)
    val (request, _) = subscribe(publisher)
    val pending = request()
    publisher.offer(1)
    assertEquals(1, Await.result(pending, 5.seconds))
  }

  @Test def latestOnlyPublisherSkipsSupersededUpdates(): Unit = {
    val publisher = new BoundedPublisher[Int](initialHistory = 1, disconnectSlow = false, capacity = 1)
    publisher.offer(0)
    val (request, _) = subscribe(publisher)
    assertEquals(0, next(request))
    (1 to 50).foreach(publisher.offer)
    assertEquals(50, next(request))
  }
}
