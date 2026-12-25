<script lang="scala">
import io.github.ondeoma.scalactive.st.EventValues.*
import stoutouwai.web.*
import io.circe.syntax.*
import stoutouwai.shared.*
import stoutouwai.web.parts.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 管理（システム管理者）: ユーザー・サービスアカウント・監査ログ・金庫のメンバー
case class State(tab: RV[String] = RV("users"), users: RV[List[UserDto]] = RV(Nil), q: RV[String] = RV(""), audit: RV[List[AuditDto]] = RV(Nil), auditLoaded: RV[Boolean] = RV(false), saName: RV[String] = RV(""), saCreate: ActionState = useAction())

def initState() = State()

def loadUsers(s: State): Unit = Toasts.report(Api.get[List[UserDto]]("/api/admin/users" + Api.query("q" -> Some(s.q.v.trim))))(s.users := _)
def loadAudit(s: State): Unit = Toasts.report(Api.get[List[AuditDto]]("/api/admin/audit?limit=200")) { a => s.audit := a; s.auditLoaded := true }

def mounted(s: State): Unit = { pageTitle("管理"); loadUsers(s); loadAudit(s) }

def openTab(s: State, v: String): Unit = { s.tab := v; if (v == "audit") loadAudit(s) }

/** 変えられなかったときも読み直す（チェックボックスを元の状態に戻す）. */
def setUser(s: State, u: UserDto, admin: Option[Boolean], disabled: Option[Boolean]): Unit =
  Api.patchUnit(s"/api/admin/users/${u.id}", UpdateUserReq(admin, disabled).asJson).onComplete { r =>
    r.failed.foreach(Toasts.error)
    loadUsers(s)
  }

/** 無効にするときは確かめる（確かめている間・やめたときは、チェックを入れない）. */
def setDisabled(s: State, u: UserDto, e: org.scalajs.dom.Event): Unit =
  if (!e.checked) setUser(s, u, None, Some(false))
  else {
    e.preventDefault()
    Dialog.confirm(s"${u.name} を無効にしますか？（ログインしている画面からもログアウトされ、APIキーも使えなくなります）", "無効にする")(
      setUser(s, u, None, Some(true)))
  }

def people(s: State) = s.users.mapC(_.filterNot(_.service))
def services(s: State) = s.users.mapC(_.filter(_.service))

def createService(s: State): Unit = if (s.saName.v.trim.nonEmpty && !s.saCreate.busy.v)
  s.saCreate.run(Api.post[UserBrief]("/api/admin/service-accounts", CreateServiceAccountReq(s.saName.v.trim).asJson)).foreach { u =>
    s.saName := ""; loadUsers(s)
    Toasts.show(s"サービスアカウント「${u.name}」を作りました。APIキーを発行し、使う金庫のメンバーに加えてください")
  }

def tab(s: State, v: String) = s.tab.mapC(x => if (x == v) "active" else "")
def isTab(s: State, v: String) = s.tab.mapC(_ == v)
def me(u: UserDto): Boolean = Store.myId.contains(u.id)
</script>

<template>
  <div class="page">
    <h1>管理</h1>
    <nav class="tabs">
      <button :class='tab(s, "users")' @click='openTab(s, "users")'>ユーザー</button>
      <button :class='tab(s, "services")' @click='openTab(s, "services")'>サービスアカウント</button>
      <button :class='tab(s, "vaults")' @click='openTab(s, "vaults")'>金庫</button>
      <button :class='tab(s, "audit")' @click='openTab(s, "audit")'>監査ログ</button>
    </nav>
    <div v-if='isTab(s, "users")'>
      <form class="row" @submit.prevent="loadUsers(s)"><input type="search" v-model="s.q" placeholder="名前・メールで絞り込み" aria-label="名前・メールで絞り込み"><button type="submit">検索</button><span class="muted small">{{ people(s).v.size }} 人</span></form>
      <p class="muted small">ユーザーは初めてログインしたときに作られます。名前とアイコンは、ログインのたびに IdP（{{ AppNames.of("sruru") }}）のものを写します。
        IdP のグループ（ADMIN_GROUPS）に入っている人は、ここでの設定によらず管理者です。
        システム管理者も、メンバーでない金庫は見えません（「金庫」のタブでメンバーを変えられます）。退職などで外す人は「無効」にしてください（セッションと APIキーがすぐに使えなくなります）。
        IdP で外した人は自動で止まり（「IdP で停止中」）、IdP で戻すと自動で戻ります。</p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>名前</th><th>メール</th><th>グループ</th><th>最終ログイン</th><th>管理者</th><th>無効</th></tr></thead>
          <tbody>
            <tr v-for="u in people(s)" :key="u.id">
              <td><Avatar :user="Some(Person(u.id.toString, u.name, u.avatarUrl))" :size="22" /> {{ u.name }} <span v-if="me(u)" class="badge">あなた</span><span v-if="u.idpRevoked" class="badge danger">IdP で停止中</span></td>
              <td class="small">{{ u.email.getOrElse("") }}</td>
              <td class="small">{{ u.groups.mkString(", ") }}</td>
              <td class="small nowrap" :title='u.lastLoginAt.map(Fmt.dateTime).getOrElse("")'>{{ u.lastLoginAt.map(Fmt.ago).getOrElse("") }}</td>
              <td><input type="checkbox" :checked="u.isAdmin" :disabled="me(u)" :aria-label='s"${u.name} を管理者にする"' @change="setUser(s, u, Some(event.checked), None)"></td>
              <td><input type="checkbox" :checked="u.disabled" :disabled="me(u)" :aria-label='s"${u.name} を無効にする"' @click="setDisabled(s, u, event)"></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
    <div v-if='isTab(s, "services")'>
      <p class="muted small">サービスアカウントは、配置の作業やスクリプトなど、人ではないものが使う利用者です。ログインはできず、ここで発行した APIキーだけで使います。
        使う金庫のメンバーに加えると、その役割の範囲で操作できます（「管理者」にすると、この管理の画面の API を使えます。必要なときだけにしてください）。
        1つの金庫を読むだけなら、金庫の設定で発行する「アクセストークン」のほうが範囲を絞れます。</p>
      <form class="row" @submit.prevent="createService(s)">
        <input type="text" v-model="s.saName" placeholder="名前（例: 配置の作業）" maxlength="100" class="grow" aria-label="サービスアカウントの名前">
        <button type="submit" class="primary" :disabled="s.saName.v.trim.isEmpty || s.saCreate.busy.v">作る</button>
      </form>
      <p v-if="s.saCreate.failed" class="error">{{ s.saCreate.errorMessage }}</p>
      <p v-if="services(s).mapC(_.isEmpty)" class="empty">サービスアカウントはまだありません。</p>
      <section v-for="u in services(s)" :key="u.id" class="panel sa">
        <div class="row">
          <h3 class="grow">{{ u.name }} <span v-if="u.disabled" class="badge danger">無効</span><span v-if="u.isAdmin" class="badge warn">管理者</span></h3>
          <label class="small"><input type="checkbox" :checked="u.isAdmin" @change="setUser(s, u, Some(event.checked), None)"> 管理者</label>
          <label class="small"><input type="checkbox" :checked="u.disabled" @click="setDisabled(s, u, event)"> 無効</label>
        </div>
        <ApiKeys :base='s"/api/admin/users/${u.id}/api-keys"' :owner="u.name" placeholder="用途（例: 本番サーバーの配置）" :scopes="KeyScopes.all" :samples="KeyScopes.samples" />
      </section>
    </div>
    <AdminVaults v-if='isTab(s, "vaults")' />
    <div v-if='isTab(s, "audit")'>
      <div class="row"><p class="muted small grow">すべての金庫とログイン・ユーザーの変更の記録です（新しい順に 200 件まで）。値そのものは残しません。</p><button class="small" @click="loadAudit(s)">読み直す</button></div>
      <AuditTable :rows="Audit.rows(s.audit.v)" :kinds="Audit.kinds" :loaded="s.auditLoaded.v" />
    </div>
  </div>
</template>

<style scoped>
.sa { margin-top: 1rem; }
.sa h3 { margin: 0; }
</style>
