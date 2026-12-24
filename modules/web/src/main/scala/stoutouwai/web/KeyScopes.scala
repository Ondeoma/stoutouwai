package stoutouwai.web

import org.scalajs.dom

/** API キーの発行の画面（sbirds-lib の parts/ApiKeys.st）に出すスコープと、使い方の例. */
object KeyScopes {

  val all: List[(String, String)] = List("read" -> "参照", "write" -> "作成・更新・削除", "admin" -> "管理（金庫のメンバー・トークン・設定）")

  private def origin: String = dom.window.location.origin

  def samples(key: String): List[(String, String)] = List(
    "使い方の例（使える金庫の一覧）" -> s"curl -fsS -H \"Authorization: Bearer $key\" $origin/api/vaults"
  )
}
