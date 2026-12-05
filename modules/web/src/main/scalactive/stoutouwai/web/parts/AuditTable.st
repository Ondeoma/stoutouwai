<script lang="scala">
import stoutouwai.web.*
import stoutouwai.shared.*

// 監査ログの表（管理の画面と、金庫の設定で使う）. 操作の種類で絞り込める
case class Props(rows: List[AuditDto], loaded: Boolean = true)

case class State(kind: RV[String] = RV(""))

def initState(props: Props) = State()

/** 操作の種類（secret・vault・token など）. */
def kindOf(a: AuditDto): String = a.action.takeWhile(_ != '.')

def kinds(props: Props): List[(String, String)] =
  List("" -> "すべての操作", "secret" -> "シークレット", "vault" -> "金庫・メンバー", "token" -> "アクセストークン", "auth" -> "ログイン",
    "api_key" -> "APIキー", "user" -> "ユーザー", "service_account" -> "サービスアカウント").filter((k, _) => k.isEmpty || props.rows.exists(kindOf(_) == k))

def shown(s: State, props: Props) = s.kind.mapC(k => props.rows.filter(a => k.isEmpty || kindOf(a) == k))

def actor(a: AuditDto): String = a.actor.map(_.name).getOrElse(a.detail.hcursor.get[String]("token").map(t => s"トークン「$t」").getOrElse(""))

/** 詳細を読める形に（知っている項目は日本語で. トークンの名前は操作者の欄に出すので除く）. */
def detail(a: AuditDto): String = a.detail.asObject.fold("") { o =>
  o.toList.filterNot((k, _) => k == "token" || k == "tokenId").map { (k, v) =>
    val str = v.asString.getOrElse(v.noSpaces)
    k match {
      case "version" => s"版 ${v.noSpaces}"
      case "from" => s"版 ${v.noSpaces} から"
      case "generated" => if (v.asBoolean.contains(true)) "ランダムに作成" else ""
      case "count" => s"${v.noSpaces} 件"
      case "format" => s"形式 $str"
      case "name" => s"「$str」"
      case "pathPrefix" => if (str.isEmpty) "範囲 すべて" else s"範囲 $str"
      case "canWrite" => if (v.asBoolean.contains(true)) "読み書き" else "読み取り"
      case "scopes" => s"スコープ ${v.asArray.fold(str)(_.flatMap(_.asString).mkString("・"))}"
      case "account" => s"サービスアカウント「$str」"
      case "members" => s"メンバー ${v.asArray.fold(0)(_.size)} 件"
      case _ => s"$k: ${str.take(80)}"
    }
  }.filter(_.nonEmpty).mkString("・")
}

/** 対象（トークンは ID ではなく名前で見せる）. */
def target(a: AuditDto): String =
  if (a.action.startsWith("token.")) a.detail.hcursor.get[String]("name").toOption.getOrElse(a.target.getOrElse("")) else a.target.getOrElse("")

def danger(a: AuditDto): Boolean = a.action.endsWith(".delete") || a.action.endsWith(".revoke") || a.action == "auth.denied"
</script>

<template>
  <div>
    <div class="row tools">
      <select v-model="s.kind" aria-label="操作の種類で絞り込み"><option v-for="k in kinds(props)" :value="k._1">{{ k._2 }}</option></select>
      <span class="muted small">{{ shown(s, props).v.size }} 件</span>
    </div>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>日時</th><th>操作者</th><th>経路</th><th>操作</th><th>対象</th><th>詳細</th></tr></thead>
        <tbody>
          <tr v-for="a in shown(s, props)" :key="a.id">
            <td class="small nowrap" :title="Fmt.dateTime(a.at)">{{ Fmt.ago(a.at) }}</td>
            <td class="small">{{ actor(a) }}</td>
            <td class="small nowrap">{{ Fmt.via(a.via) }}</td>
            <td class="nowrap"><span :class='if (danger(a)) "badge danger" else "badge"' :title="a.action">{{ Fmt.action(a.action) }}</span></td>
            <td class="small target"><code v-if="target(a).nonEmpty">{{ target(a) }}</code></td>
            <td class="small muted detail">{{ detail(a) }}</td>
          </tr>
          <tr v-if="props.loaded && shown(s, props).v.isEmpty"><td colspan="6" class="muted">記録はありません</td></tr>
          <tr v-if="!props.loaded"><td colspan="6" class="muted">読み込み中…</td></tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.tools { margin-bottom: .5rem; gap: .6rem; }
td:nth-child(2) { min-width: 6rem; }
td:nth-child(6) { min-width: 9rem; }
.target { word-break: break-all; max-width: 18rem; }
.detail { word-break: break-all; max-width: 22rem; }
</style>
