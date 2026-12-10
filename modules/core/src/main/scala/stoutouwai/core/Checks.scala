package stoutouwai.core

import java.time.Instant

/** APIキー・アクセストークンの発行で共通の確かめ. */
object Checks {

  /** 名前（空でなく100文字まで）と有効期限（日. 0 か省略で無期限. maxDays まで）. 正しければ None. */
  def nameAndExpiry(name: String,
                    days: Option[Int],
                    maxDays: Int = 3650,
                    tooLong: ErrorCode = ErrorCode.ApiKeyExpiryTooLong): Option[ErrorCode] =
    if name.trim.isEmpty then Some(ErrorCode.NameRequired)
    else if name.trim.length > 100 then Some(ErrorCode.NameTooLong)
    else if days.exists(d => d < 0 || d > maxDays) then Some(tooLong)
    else None

  /** 有効期限の日時（0 か省略なら無期限）. */
  def expiresAt(days: Option[Int], now: Instant = Instant.now()): Option[Instant] =
    days.filter(_ > 0).map(d => now.plusSeconds(d.toLong * 86400))
}
