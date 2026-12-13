package model
package api

import org.joda.time.DateTime
import play.api.libs.json.{Json, OWrites}
import play.api.libs.json.JodaWrites.JodaDateTimeWrites

final case class UserInfo(
  id: String,
  displayName: Option[String],
  name: Option[String],
  email: Option[String],
  created: DateTime,
  isAdmin: Boolean,
  isBlocked: Boolean
)

object UserInfo {
  def fromDb(dbUser: db.User): UserInfo = {
    UserInfo(
      id = dbUser.id,
      displayName = dbUser.displayName,
      name = dbUser.name,
      email = dbUser.email,
      created = dbUser.created,
      isAdmin = dbUser.isAdmin,
      isBlocked = dbUser.isBlocked
    )
  }

  implicit val jsonWrites: OWrites[UserInfo] = Json.writes[UserInfo]
}
