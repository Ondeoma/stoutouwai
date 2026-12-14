package stoutouwai.web

import stoutouwai.shared.*

import scala.scalajs.js

/** 表示の補助. */
object Fmt {

  // 日時の表示（2026/11/15 09:30・「3分前」）は sbirds-lib
  export sbirds.web.Dates.{ago, dateTime}

  /** アイコン（parts/Avatar）に出す人. */
  def person(u: UserBrief): Person = Person(u.id.toString, u.name, u.avatarUrl)

  private val actions = Map(
    "auth.login" -> "ログイン",
    "auth.denied" -> "ログインの拒否",
    "user.update" -> "ユーザーの変更",
    "api_key.create" -> "APIキーの発行",
    "api_key.revoke" -> "APIキーの失効",
    "vault.create" -> "金庫の作成",
    "vault.update" -> "金庫の説明の変更",
    "vault.delete" -> "金庫の削除",
    "vault.undelete" -> "消した金庫を戻す",
    "vault.members" -> "メンバーの変更",
    "vault.rotate_key" -> "金庫の鍵の作り直し",
    "access.denied" -> "権限のない操作（拒否）",
    "secret.read" -> "値の取り出し",
    "secret.create" -> "シークレットの作成",
    "secret.update" -> "値の変更",
    "secret.describe" -> "説明の変更",
    "secret.delete" -> "シークレットの削除",
    "secret.undelete" -> "消したシークレットを戻す",
    "secret.restore" -> "前の版に戻す",
    "secret.version_delete" -> "前の版の削除",
    "secret.export" -> "まとめて取り出し",
    "token.create" -> "トークンの発行",
    "token.revoke" -> "トークンの失効"
  )

  /** 監査ログの操作の名前（知らないものはそのまま）. */
  def action(a: String): String = actions.getOrElse(a, a)

  /** 監査ログの経路. */
  def via(v: String): String = v match {
    case "web" => "画面"
    case "api" => "APIキー"
    case "token" => "アクセストークン"
    case x => x
  }

  /** 有効期限の表示と、付ける badge のクラス（過ぎた・14日以内なら知らせる）. */
  def expiry(e: Option[Timestamp]): (String, String) = e match {
    case None => ("無期限", "")
    case Some(t) =>
      val d = (t.toDate.getTime() - js.Date.now()) / 86400000.0
      if (d < 0) ("期限切れ", "badge danger")
      else if (d < 14) (s"あと ${math.ceil(d).toInt} 日", "badge warn")
      else (dateTime(t), "")
  }
}
