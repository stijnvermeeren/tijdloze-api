package util

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.{Attributes, Outlet, SourceShape}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.stage.{AsyncCallback, GraphStage, GraphStageLogic, OutHandler}
import scala.collection.mutable

private[util] final class BoundedPublisher[A](initialHistory: Int, disconnectSlow: Boolean, capacity: Int = 10) {
  require(capacity > 0 && initialHistory >= 0 && initialHistory <= capacity)

  private val lock = new AnyRef
  private var messages = Vector.empty[(Long, A)]
  private var nextId = 0L
  private val subscribers = mutable.Set.empty[Subscriber]

  private final class Subscriber(val notifyStage: () => Unit) {
    var notificationPending = false
  }

  def offer(message: A): Unit = lock.synchronized {
    // All subscribers share this bounded history; slow subscribers skip messages that have fallen out of it.
    if (messages.size == capacity) messages = messages.tail
    messages = messages :+ (nextId -> message)
    nextId += 1
    subscribers.foreach { subscriber =>
      if (!subscriber.notificationPending) {
        subscriber.notificationPending = true
        subscriber.notifyStage()
      }
    }
  }

  def source: Source[A, NotUsed] = Source.fromGraph(new GraphStage[SourceShape[A]] {
    private val out = Outlet[A]("BoundedPublisher.out")
    override val shape: SourceShape[A] = SourceShape(out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with OutHandler {
        private var cursor: Option[Long] = None
        private val notification: AsyncCallback[Unit] = getAsyncCallback[Unit] { _ =>
          lock.synchronized {
            subscriber.notificationPending = false
          }
          emitIfAvailable()
        }
        private val subscriber = new Subscriber(() => notification.invoke(()))

        override def preStart(): Unit = lock.synchronized {
          if (initialHistory != 1) {
            cursor = Some(messages.takeRight(initialHistory).headOption.map(_._1).getOrElse(nextId))
          }
          subscribers += subscriber
        }

        override def postStop(): Unit = lock.synchronized {
          subscribers -= subscriber
        }

        override def onPull(): Unit = emitIfAvailable()

        private def emitIfAvailable(): Unit = {
          val (overflow, next) = lock.synchronized {
            val fellBehind = cursor.exists(id => messages.headOption.exists(_._1 > id))
            val next = if (isAvailable(out)) {
              cursor match {
                case None => messages.lastOption
                case Some(id) => messages.find(_._1 >= id)
              }
            } else None
            (fellBehind && disconnectSlow, next)
          }
          if (overflow) {
            failStage(new IllegalStateException("Subscriber fell behind the retained message history."))
          } else {
            next.foreach { case (id, message) =>
              cursor = Some(id + 1)
              push(out, message)
            }
          }
        }

        setHandler(out, this)
      }
  })
}
