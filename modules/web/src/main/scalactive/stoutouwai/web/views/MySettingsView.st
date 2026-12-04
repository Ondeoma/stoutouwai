<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import io.circe.syntax.*
import org.scalajs.dom
import stoutouwai.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 個人設定: プロフィール・画面の色・APIキー
case class State(keys: RV[List[ApiKeyDto]] = RV(Nil),
                 keyName: RV[String] = RV(""),
                 scopes: RV[List[String]] = RV(List("read")),
                 days: RV[String] = RV("90"),
                 created: RV[Option[String]] = RV(None),
                 create: ActionState = useAction())

def initState() = State()

def mounted(s: State): Unit = {
  pageTitle("個人設定")
  loadKeys(s)
  LeaveGuard.install(() => s.created.v.isDefined, "発行した APIキーを、まだ控えていないかもしれません。この画面を離れると二度と表示できません。移りますか？", "移る")
}

def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def myName = Store.me.mapC(_.map(_.name).getOrElse(""))
def myEmail = Store.me.mapC(_.flatMap(_.email).getOrElse(""))

def loadKeys(s: State): Unit = Toasts.report(Api.get[List[ApiKeyDto]]("/api/me/api-keys"))(s.keys := _)

def canCreate(s: State) = computed(s.keyName.v.trim.nonEmpty && s.scopes.v.nonEmpty && !s.create.busy.v)

def createKey(s: State): Unit = if (canCreate(s).v)
  s.create.run(Api.post[CreatedApiKeyDto]("/api/me/api-keys", CreateApiKeyReq(s.keyName.v.trim, s.scopes.v, s.days.v.toIntOption).asJson)).foreach { r =>
    s.created := Some(r.key); s.keyName := ""; s.scopes := List("read"); loadKeys(s)
  }

def revoke(s: State, k: ApiKeyDto): Unit =
  Dialog.confirm(s"APIキー「${k.name}」を失効させますか？使っているプログラムは使えなくなります。", "失効させる") {
    Toasts.report(Api.delete(s"/api/me/api-keys/${k.id}")) { _ => Toasts.show(s"「${k.name}」を失効させました"); loadKeys(s) }
  }

def onceRows(s: State) = s.created.mapC(_.fold(List.empty[(String, String)])(k =>
  List("APIキー" -> k, "使い方の例（自分の金庫の一覧）" -> s"curl -fsS -H \"Authorization: Bearer $k\" ${dom.window.location.origin}/api/vaults")
))

def scopeLabel(sc: String): String = sc match {
  case "read" => "参照"
  case "write" => "作成・更新・削除"
  case "admin" => "管理"
  case x => x
}
</script>

<template>
  <div class="page narrow">
    <h1>個人設定</h1>
    <section class="panel">
      <h2>プロフィール</h2>
      <div class="row avatar-row">
        <Avatar :user="meBrief.v" :size="64" />
        <div>
          <div><b>{{ myName }}</b> <span v-if="Store.isAdmin" class="badge">システム管理者</span></div>
          <div class="muted small">{{ myEmail }}</div>
        </div>
      </div>
      <p class="muted small">名前とアイコンは、ログインに使うサービス（{{ AppNames.of("sruru") }}）で登録したものです。{{ AppNames.of("sruru") }} で変えると、次にログインしたときに反映されます（アイコンを外したときも同じです）。</p>
    </section>

    <section class="panel">
      <h2>画面の表示</h2>
      <div class="field"><span>画面の色（この端末に記憶します）</span>
        <div class="chips">
          <button v-for="o in Theme.options" :class='Theme.current.mapC(c => if (c == o._1) "chip active" else "chip")' @click="Theme.set(o._1)">{{ o._2 }}</button>
        </div>
      </div>
    </section>

    <section class="panel">
      <h2>APIキー（REST API）</h2>
      <p class="muted small">プログラムから、あなたの代わりに {{ AppNames.self }} の REST API を使うためのキーです。<code>Authorization: Bearer &lt;キー&gt;</code> で送ります。
        権限は「あなたの金庫の役割」と「キーのスコープ」の両方を満たす範囲です。</p>
      <p class="small"><b>サーバーや CI には、APIキーではなく、金庫の設定で発行する「アクセストークン」を使ってください</b>（金庫とパスの範囲を絞れ、人が抜けても困りません）。</p>
      <form @submit.prevent="createKey(s)">
        <div class="row">
          <input type="text" v-model="s.keyName" placeholder="用途（例: 手元のスクリプト）" maxlength="100" class="grow" aria-label="APIキーの用途">
          <select v-model="s.days" aria-label="有効期限"><option value="30">30日</option><option value="90">90日</option><option value="365">1年</option><option value="">無期限</option></select>
        </div>
        <div class="row scopes">
          <span class="small muted">スコープ:</span>
          <label class="small"><input type="checkbox" value="read" v-model="s.scopes"> 参照（read）</label>
          <label class="small"><input type="checkbox" value="write" v-model="s.scopes"> 作成・更新・削除（write）</label>
          <label class="small" title="金庫のメンバー・トークン・設定を変える"><input type="checkbox" value="admin" v-model="s.scopes"> 管理（admin）</label>
        </div>
        <p v-if="s.scopes.mapC(_.isEmpty)" class="error small">スコープを1つ以上選んでください</p>
        <p v-if='s.days.v == ""' class="warn small">無期限のキーは、漏れたときに気づきにくくなります。できるだけ期限を付けてください。</p>
        <p v-if="s.create.failed" class="error">{{ s.create.errorMessage }}</p>
        <button type="submit" class="primary" :disabled="!canCreate(s).v">発行</button>
      </form>
      <OnceBox v-if="s.created.mapC(_.isDefined)" message="APIキーを発行しました。" :rows="onceRows(s).v" note="安全な場所（パスワードの管理ツールなど）に保存してください。" :onClose="_ => s.created := None" />
      <div class="table-wrap keys">
        <table class="list">
          <thead><tr><th>用途</th><th class="hide-sp">キー</th><th>スコープ</th><th>有効期限</th><th>最終使用</th><th></th></tr></thead>
          <tbody>
            <tr v-for="k in s.keys" :key="k.id">
              <td>{{ k.name }}<div class="muted small">{{ Fmt.ago(k.createdAt) }}</div></td>
              <td class="hide-sp"><code>{{ k.prefix }}…</code></td>
              <td class="small">{{ k.scopes.map(scopeLabel).mkString("・") }}</td>
              <td class="small nowrap"><span :class="Fmt.expiry(k.expiresAt)._2">{{ Fmt.expiry(k.expiresAt)._1 }}</span></td>
              <td class="small nowrap">{{ k.lastUsedAt.map(Fmt.ago).getOrElse("未使用") }}</td>
              <td><button class="danger small" @click="revoke(s, k)">失効</button></td>
            </tr>
            <tr v-if="s.keys.mapC(_.isEmpty)"><td colspan="6" class="muted">発行済みの APIキーはありません</td></tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.avatar-row { margin-bottom: .8rem; gap: 1rem; }
.scopes { margin: .5rem 0; flex-wrap: wrap; }
.keys { margin-top: 1rem; }
.keys td:first-child { min-width: 8rem; }
.warn { color: var(--warn); }
</style>
