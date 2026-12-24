package stoutouwai.web

import sbirds.web.AuditRow
import stoutouwai.shared.*

/** 監査ログの表（sbirds-lib の parts/AuditTable.st）に出す形. */
object Audit {

  /** 絞り込める操作の種類. */
  val kinds: List[(String, String)] = List(
    "secret" -> "シークレット",
    "vault" -> "金庫・メンバー",
    "token" -> "アクセストークン",
    "auth" -> "ログイン",
    "api_key" -> "APIキー",
    "user" -> "ユーザー",
    "service_account" -> "サービスアカウント"
  )

  def rows(as: List[AuditDto]): List[AuditRow] = as.map(row)

  private def row(a: AuditDto): AuditRow =
    AuditRow(a.id, a.at, actor(a), Fmt.via(a.via), a.action, Fmt.action(a.action), target(a), detail(a))

  private def actor(a: AuditDto): String =
    a.actor.map(_.name).getOrElse(a.detail.hcursor.get[String]("token").map(t => s"トークン「$t」").getOrElse(""))

  /** 詳細を読める形に（知っている項目は日本語で. 操作者の欄に出すものは除く）. */
  private def detail(a: AuditDto): String =
    AuditRow.detail(a.detail, hide = Set("token", "tokenId")) {
      case ("version", v) => s"版 ${v.noSpaces}"
      case ("from", v) => s"版 ${v.noSpaces} から"
      case ("generated", v) => if (v.asBoolean.contains(true)) "ランダムに作成" else ""
      case ("count", v) => s"${v.noSpaces} 件"
      case ("format", v) => s"形式 ${AuditRow.text(v)}"
      case ("name", v) => s"「${AuditRow.text(v)}」"
      case ("pathPrefix", v) => if (AuditRow.text(v).isEmpty) "範囲 すべて" else s"範囲 ${AuditRow.text(v)}"
      case ("canWrite", v) => if (v.asBoolean.contains(true)) "読み書き" else "読み取り"
      case ("scopes", v) => s"スコープ ${v.asArray.fold(AuditRow.text(v))(_.flatMap(_.asString).mkString("・"))}"
      case ("account", v) => s"サービスアカウント「${AuditRow.text(v)}」"
      case ("members", v) => s"メンバー ${v.asArray.fold(0)(_.size)} 件"
    }

  /** 対象（トークンは ID ではなく名前で見せる）. */
  private def target(a: AuditDto): String =
    Option.when(a.action.startsWith("token."))(a.detail.hcursor.get[String]("name").toOption).flatten
      .orElse(a.target).getOrElse("")
}
