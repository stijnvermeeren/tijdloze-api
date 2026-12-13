package util.currentlist

import org.apache.pekko.stream.{Attributes, Outlet, SourceShape}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.stage.{AsyncCallback, GraphStage, GraphStageLogic, OutHandler}
import play.api.libs.json.JsValue

import scala.collection.mutable

private[currentlist] final class CurrentListPublisher {
  private val lock = new AnyRef
  private var lastMessage: Option[JsValue] = None
  private val subscribers = mutable.Set.empty[Subscriber]

  private final class Subscriber(val notifyStage: () => Unit) {
    val pending = mutable.Queue.empty[JsValue]
    var notificationPending = false
  }

  def offer(message: JsValue): Unit = lock.synchronized {
    lastMessage = Some(message)
    subscribers.foreach { subscriber =>
      // Keep room for the four updates produced when adding a new song and its artist and album.
      if (subscriber.pending.size == 4) subscriber.pending.dequeue()
      subscriber.pending.enqueue(message)
      if (!subscriber.notificationPending) {
        subscriber.notificationPending = true
        subscriber.notifyStage()
      }
    }
  }

  def source: Source[JsValue, ?] = Source.fromGraph(new GraphStage[SourceShape[JsValue]] {
    private val out = Outlet[JsValue]("CurrentListPublisher.out")
    override val shape = SourceShape(out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with OutHandler {
        private var snapshot: Option[JsValue] = None
        private val notification: AsyncCallback[Unit] = getAsyncCallback[Unit] { _ =>
          lock.synchronized {
            subscriber.notificationPending = false
          }
          emitIfAvailable()
        }
        private val subscriber = new Subscriber(() => notification.invoke(()))

        // Register atomically with the snapshot so no publication can fall between them.
        override def preStart(): Unit = lock.synchronized {
          snapshot = lastMessage
          subscribers += subscriber
        }

        override def postStop(): Unit = lock.synchronized {
          subscribers -= subscriber
        }

        override def onPull(): Unit = emitIfAvailable()

        private def emitIfAvailable(): Unit = {
          if (isAvailable(out)) {
            val next = snapshot match {
              case some @ Some(_) =>
                snapshot = None
                some
              case None =>
                lock.synchronized {
                  if (subscriber.pending.nonEmpty) Some(subscriber.pending.dequeue()) else None
                }
            }
            next.foreach(push(out, _))
          }
        }

        setHandler(out, this)
      }
  })
}
