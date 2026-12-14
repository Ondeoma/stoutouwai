<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import stoutouwai.shared.*
import org.scalajs.dom

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 金庫の設定: 説明・メンバー（人・グループと役割）・アクセストークン・消したシークレット・監査ログ・削除. メンバーの一覧のほかは管理者だけ
case class Props(name: String)

/** 編集中のメンバー（人かグループのどちらか）. */
case class Row(user: Option[UserBrief], group: Option[String], role: String) {
  def key: String = user.map(_.id.toString).orElse(group.map("g:" + _)).getOrElse("")
  def label: String = user.map(_.name).orElse(group.map(g => s"グループ: $g")).getOrElse("")
  def isPersonAdmin: Boolean = user.isDefined && role == VaultRole.Admin
}

case class State(vault: RV[Option[VaultDto]] = RV(None),
                 description: RV[String] = RV(""),
                 saveInfo: ActionState = useAction(),
                 members: RV[List[Row]] = RV(Nil),
                 // 読み込んだときのメンバー（変更があるかを比べる）
                 original: RV[List[Row]] = RV(Nil),
                 group: RV[String] = RV(""),
                 saveMembers: ActionState = useAction(),
                 folders: RV[List[String]] = RV(Nil),
                 tokens: RV[List[VaultTokenDto]] = RV(Nil),
                 tokenName: RV[String] = RV(""),
                 tokenPrefix: RV[String] = RV(""),
                 tokenWrite: RV[Boolean] = RV(false),
                 tokenDays: RV[String] = RV("90"),
                 createToken: ActionState = useAction(),
                 created: RV[Option[CreatedVaultTokenDto]] = RV(None),
                 deleted: RV[List[DeletedSecretDto]] = RV(Nil),
                 audit: RV[List[AuditDto]] = RV(Nil),
                 auditLoaded: RV[Boolean] = RV(false))

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(s"${props.name} の設定")
  load(s, props)
  LeaveGuard.install(() => dirty(s).v || s.created.v.isDefined, "保存していないメンバーの変更か、まだ控えていないトークンがあります。捨てて移りますか？")
}

def load(s: State, props: Props): Unit =
  Toasts.report(Api.vault(props.name)) { v =>
    s.vault := Some(v); s.description := v.description
    loadMembers(s, props)
    if (v.role == VaultRole.Admin) {
      loadTokens(s, props); loadAudit(s, props); loadDeleted(s, props)
      // 接頭辞の候補（今あるフォルダー）
      Api.secrets(props.name).foreach(xs => s.folders := xs.flatMap(x => folders(x.path)).distinct.sorted)
    }
  }

/** パスの上のフォルダーをすべて（a/b/C → a/・a/b/）. */
def folders(path: String): List[String] = {
  val parts = path.split("/").toList.dropRight(1)
  parts.indices.toList.map(i => parts.take(i + 1).mkString("", "/", "/"))
}

def loadMembers(s: State, props: Props): Unit =
  Toasts.report(Api.members(props.name)) { ms => setRows(s, ms) }
def setRows(s: State, ms: List[MemberDto]): Unit = {
  val rows = ms.map(m => Row(m.user, m.group, m.role))
  s.members := rows; s.original := rows
}
def loadTokens(s: State, props: Props): Unit = Toasts.report(Api.tokens(props.name))(s.tokens := _)
def loadDeleted(s: State, props: Props): Unit = Toasts.report(Api.deletedSecrets(props.name))(s.deleted := _)
def loadAudit(s: State, props: Props): Unit = Toasts.report(Api.vaultAudit(props.name)) { a => s.audit := a; s.auditLoaded := true }

def isAdmin(s: State) = s.vault.mapC(_.exists(_.role == VaultRole.Admin))

def jump(id: String): Unit = Option(dom.document.getElementById(id)).foreach(_.scrollIntoView(true))

// ---------------------------------------------------------------- 説明

def infoDirty(s: State) = computed(s.vault.v.exists(_.description != s.description.v.trim))

def saveInfo(s: State, props: Props): Unit =
  s.saveInfo.run(Api.updateVault(props.name, s.description.v)).foreach { v => s.vault := Some(v); s.description := v.description; Toasts.show("説明を保存しました") }

// ---------------------------------------------------------------- メンバー

def roles: List[(String, String)] = VaultRole.all.map(r => r -> VaultRole.label(r))
def roleHelp(r: String): String = r match {
  case VaultRole.Admin => "管理: メンバー・アクセストークン・金庫の設定を変える（書き込みもできる）"
  case VaultRole.Write => "書き込み: シークレットを追加・変更・削除する（読み取りもできる）"
  case _ => "読み取り: 値を見る・コピーする・取り出す"
}

def dirty(s: State) = computed(s.members.v != s.original.v)
/** 管理者の人がいない（グループだけでは、だれも設定を変えられなくなるおそれがある）. */
def noAdmin(s: State) = s.members.mapC(!_.exists(_.isPersonAdmin))
def myId: String = Store.myId.map(_.toString).getOrElse("")
def isMe(r: Row): Boolean = r.user.exists(_.id.toString == myId)
/** 自分の管理の役割を外そうとしている（システム管理者でなければ、設定を変えられなくなる）. */
def droppingSelf(s: State) = computed(
  s.original.v.exists(r => isMe(r) && r.role == VaultRole.Admin) && !s.members.v.exists(r => isMe(r) && r.role == VaultRole.Admin)
)

/** 並べ方: 管理 → 書き込み → 読み取り、同じ役割の中は人 → グループ、名前の順. */
def sorted(s: State) = s.members.mapC(_.sortBy(r => (-VaultRole.rank(r.role), r.user.isEmpty, r.label)))
def countOf(s: State, role: String) = s.members.mapC(_.count(_.role == role))

def change(s: State)(f: List[Row] => List[Row]): Unit = s.members := f(s.members.v)

def addUser(s: State, u: UserBrief): Unit =
  if (s.members.v.exists(_.user.exists(_.id == u.id))) Toasts.show(s"${u.name} はもうメンバーです")
  else change(s)(_ :+ Row(Some(u), None, VaultRole.Read))

def addGroup(s: State): Unit = {
  val g = s.group.v.trim
  if (g.nonEmpty && s.members.v.exists(_.group.contains(g))) Toasts.show(s"グループ $g はもうメンバーです")
  else if (g.nonEmpty) change(s)(_ :+ Row(None, Some(g), VaultRole.Read))
  s.group := ""
}

def setRole(s: State, r: Row, role: String): Unit = change(s)(_.map(x => if (x.key == r.key) x.copy(role = role) else x))
def removeRow(s: State, r: Row): Unit = change(s)(_.filterNot(_.key == r.key))
def exclude(s: State) = s.members.mapC(_.flatMap(_.user.map(_.id.toString)))

def saveMembers(s: State, props: Props): Unit = {
  def go(): Unit = {
    val req = s.members.v.map(r => MemberReq(r.user.map(_.id), r.group, r.role))
    s.saveMembers.run(Api.setMembers(props.name, req)).foreach { ms =>
      setRows(s, ms); Toasts.show("メンバーを保存しました")
      // 自分の役割を下げたときは、見られる範囲が変わる
      Api.vault(props.name).onComplete(r => if (r.isFailure) Router.go("/") else r.foreach(v => s.vault := Some(v)))
    }
  }
  if (droppingSelf(s).v && !Store.isAdmin.v)
    Dialog.confirm("あなたの「管理」の役割を外します。保存すると、この金庫の設定・メンバー・トークンを変えられなくなります。よろしいですか？", "外して保存")(go())
  else go()
}

// ---------------------------------------------------------------- アクセストークン

def prefixOk(s: State) = s.tokenPrefix.mapC(p => p.trim.isEmpty || Rules.pathPrefix(p.trim))

def createToken(s: State, props: Props): Unit = {
  val req = CreateVaultTokenReq(s.tokenName.v.trim, Some(s.tokenPrefix.v.trim).filter(_.nonEmpty), s.tokenWrite.v, s.tokenDays.v.toIntOption)
  s.createToken.run(Api.createToken(props.name, req)).foreach { r =>
    s.created := Some(r); s.tokenName := ""; s.tokenPrefix := ""; s.tokenWrite := false
    loadTokens(s, props); loadAudit(s, props)
  }
}

def revoke(s: State, props: Props, t: VaultTokenDto): Unit =
  Dialog.confirm(s"アクセストークン「${t.name}」を失効させますか？このトークンを使っているサーバー・CI は値を取り出せなくなります。", "失効させる") {
    Toasts.report(Api.revokeToken(props.name, t.id)) { _ => Toasts.show(s"「${t.name}」を失効させました"); loadTokens(s, props); loadAudit(s, props) }
  }

def origin: String = dom.window.location.origin

/** 発行した直後に見せるもの: トークンと取り出し方の例（curl と scripts/fetch-env.sh）. */
def onceRows(s: State, props: Props) = s.created.mapC(_.fold(List.empty[(String, String)]) { c =>
  val p = c.info.pathPrefix
  val q = if (p.isEmpty) "" else s"&prefix=${Api.enc(p)}"
  List(
    "アクセストークン" -> c.token,
    "まとめて .env に取り出す（curl）" ->
      s"curl -fsS -H \"Authorization: Bearer ${c.token}\" \"$origin/api/vaults/${props.name}/env?format=dotenv$q\" > .env",
    "リポジトリの scripts/fetch-env.sh で取り出す" ->
      s"STOUTOUWAI_URL=$origin STOUTOUWAI_TOKEN=${c.token} scripts/fetch-env.sh ${props.name}${if (p.isEmpty) "" else " " + p} > .env"
  )
})
def onceNote(props: Props): String =
  s"形式は format=dotenv・systemd（EnvironmentFile 用）・shell（export 付き）・json。1つだけなら GET /api/vaults/${props.name}/secrets/<パス>。トークンは、サーバーの環境変数や CI のシークレットに入れてください。"

def scope(t: VaultTokenDto): String = if (t.pathPrefix.isEmpty) "すべてのパス" else t.pathPrefix
def access(t: VaultTokenDto): String = if (t.canWrite) "読み書き" else "読み取り"

// ---------------------------------------------------------------- 消したシークレット

def undelete(s: State, props: Props, x: DeletedSecretDto): Unit =
  Dialog.confirm(s"${x.path} を戻しますか？ 消したときの値と版の履歴が戻り、アクセストークンからも読めるようになります。", "戻す", danger = false) {
    Toasts.report(Api.undeleteSecret(props.name, x.id)) { d =>
      Toasts.show(s"${d.path} を戻しました（版 ${d.version}）"); loadDeleted(s, props); loadAudit(s, props)
    }
  }

// ---------------------------------------------------------------- 鍵の作り直し・削除

def rotateKey(props: Props): Unit =
  Dialog.confirm(s"金庫「${props.name}」の鍵を作り直し、すべての版を暗号化し直しますか？", "作り直す", danger = false) {
    Toasts.report(Api.rotateKey(props.name)) { j =>
      Toasts.show(s"金庫の鍵を作り直しました（${j.hcursor.get[Int]("versions").getOrElse(0)} 個の版を暗号化し直しました）")
    }
  }

def deleteVault(s: State, props: Props): Unit =
  Dialog.prompt(s"金庫「${props.name}」を消します。シークレット・版の履歴はすべて読めなくなり、アクセストークンも失効します（${Rules.DeletedKeepDays} 日の間は、金庫の一覧から戻せます）。確かめるため、金庫の名前を入れてください。", ok = "消す", danger = true, placeholder = props.name) { typed =>
    if (typed.trim != props.name) Toasts.show("名前が違うため、消しませんでした", error = true)
    else Toasts.report(Api.deleteVault(props.name)) { _ => Toasts.show(s"金庫「${props.name}」を消しました"); Router.go("/") }
  }
</script>

<template>
  <div class="page narrow">
    <div class="row head">
      <RouterLink to="/" class="muted">金庫</RouterLink><span class="muted">/</span>
      <RouterLink :to="Paths.vault(props.name)">{{ props.name }}</RouterLink><span class="muted">/</span>
      <h1 class="grow">設定</h1>
      <RouterLink :to="Paths.vault(props.name)" class="btn">シークレットへ戻る</RouterLink>
    </div>
    <nav v-if="isAdmin(s)" class="jump small" aria-label="この画面の中の移動">
      <button class="ghost small" @click='jump("members")'>メンバー</button>
      <button class="ghost small" @click='jump("tokens")'>アクセストークン</button>
      <button class="ghost small" @click='jump("deleted")'>消したシークレット</button>
      <button class="ghost small" @click='jump("audit")'>監査ログ</button>
      <button class="ghost small" @click='jump("danger")'>金庫を消す</button>
    </nav>

    <section v-if="isAdmin(s)" class="panel">
      <h2>説明</h2>
      <form @submit.prevent="saveInfo(s, props)">
        <textarea v-model="s.description" rows="3" maxlength="1000" placeholder="何のシークレットを入れるか・使っているサービス・問い合わせ先" aria-label="金庫の説明"></textarea>
        <p v-if="s.saveInfo.failed" class="error">{{ s.saveInfo.errorMessage }}</p>
        <div class="row right"><button type="submit" class="primary" :disabled="!infoDirty(s).v">保存</button></div>
      </form>
    </section>

    <section id="members" class="panel">
      <h2>メンバー <span class="muted small">管理 {{ countOf(s, VaultRole.Admin) }}・書き込み {{ countOf(s, VaultRole.Write) }}・読み取り {{ countOf(s, VaultRole.Read) }}</span></h2>
      <ul class="small muted roles">
        <li v-for="r in roles">{{ roleHelp(r._1) }}</li>
      </ul>
      <p class="muted small">グループは、ログインに使うサービス（{{ AppNames.of("sruru") }}）のグループ名です。システム管理者は、どの金庫でも管理者として扱います。</p>
      <div class="table-wrap">
        <table class="list">
          <tbody>
            <tr v-for="r in sorted(s)" :key="r.key">
              <td><Avatar v-if="r.user.isDefined" :user="r.user.map(Fmt.person)" :size="22" /> {{ r.label }} <span v-if="isMe(r)" class="badge">あなた</span><span v-if="r.user.exists(_.bot)" class="badge" title="サーバー・スクリプト用の利用者">サービス</span></td>
              <td class="nowrap">
                <select v-if="isAdmin(s)" @change="setRole(s, r, Dom.value(event))" :title="roleHelp(r.role)" :aria-label='s"${r.label} の役割"'><option v-for="o in roles" :value="o._1" :selected="o._1 == r.role">{{ o._2 }}</option></select>
                <span v-else class="badge" :title="roleHelp(r.role)">{{ VaultRole.label(r.role) }}</span>
              </td>
              <td v-if="isAdmin(s)" class="actions"><button class="small" @click="removeRow(s, r)" :aria-label='s"${r.label} を外す"'>外す</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="isAdmin(s)" class="add">
        <UserPicker :search="UserSearch.search" :hint="UserSearch.hint" :onPick="p => UserSearch(p).foreach(addUser(s, _))" :exclude="exclude(s).v" placeholder="人を名前で探して加える" />
        <form class="row" @submit.prevent="addGroup(s)">
          <input type="text" v-model="s.group" placeholder="グループ名（例: developers）" class="grow" maxlength="200" aria-label="加えるグループ名">
          <button type="submit" :disabled="s.group.v.trim.isEmpty">グループを加える</button>
        </form>
        <p class="muted small">加えた人・グループは「読み取り」から始まります。保存するまで反映されません。</p>
        <p v-if="noAdmin(s)" class="error small">「管理」の人が1人は必要です（グループだけでは保存できません）。</p>
        <p v-if="droppingSelf(s).v && !Store.isAdmin.v" class="warn small">あなたの「管理」の役割を外そうとしています。保存すると、この画面の設定を変えられなくなります。</p>
        <p v-if="s.saveMembers.failed" class="error">{{ s.saveMembers.errorMessage }}</p>
        <div class="row right">
          <span v-if="dirty(s)" class="warn small grow">保存していない変更があります</span>
          <button :disabled="!dirty(s).v" @click="s.members := s.original.v">元に戻す</button>
          <button class="primary" :disabled="!dirty(s).v || noAdmin(s).v" @click="saveMembers(s, props)">メンバーを保存</button>
        </div>
      </div>
    </section>

    <section v-if="isAdmin(s)" id="tokens" class="panel">
      <h2>アクセストークン</h2>
      <p class="muted small">サーバーや CI から、人のログインなしにシークレットを取り出すためのトークンです。<code>Authorization: Bearer &lt;トークン&gt;</code> で送ります。
        使う場所ごとに分けて発行すると、漏れたときにそのトークンだけを失効させられます。トークンでは、メンバーや設定は変えられません。</p>
      <form @submit.prevent="createToken(s, props)">
        <div class="row">
          <input type="text" v-model="s.tokenName" placeholder="用途（例: 本番サーバー・CI のデプロイ）" maxlength="100" class="grow" required aria-label="トークンの用途">
          <select v-model="s.tokenDays" aria-label="有効期限"><option value="30">30日</option><option value="90">90日</option><option value="365">1年</option><option value="">無期限</option></select>
        </div>
        <div class="row opts">
          <input type="text" v-model="s.tokenPrefix" placeholder="パスの接頭辞（空ならすべて。例: prod/）" maxlength="200" class="grow mono" list="vault-folders" aria-label="パスの接頭辞" spellcheck="false">
          <datalist id="vault-folders"><option v-for="f in s.folders" :value="f"></option></datalist>
          <label class="check small"><input type="checkbox" v-model="s.tokenWrite"> 書き込みも許す</label>
        </div>
        <p v-if="!prefixOk(s).v" class="error small">接頭辞は / で終わるパス（例: prod/）にしてください</p>
        <p v-if="s.tokenWrite" class="warn small">書き込みを許すと、このトークンで接頭辞の下のシークレットを変えたり消したりできます。CI で値を取り出すだけなら、外しておくのが安全です。</p>
        <p v-if='s.tokenDays.v == ""' class="warn small">無期限のトークンは、漏れたときに気づきにくくなります。できるだけ期限を付けてください。</p>
        <p v-if="s.createToken.failed" class="error">{{ s.createToken.errorMessage }}</p>
        <button type="submit" class="primary" :disabled="s.tokenName.v.trim.isEmpty || !prefixOk(s).v || s.createToken.busy.v">発行</button>
      </form>
      <OnceBox v-if="s.created.mapC(_.isDefined)" message="アクセストークンを発行しました。" :rows="onceRows(s, props).v" :note="onceNote(props)" :onClose="_ => s.created := None" />
      <div class="table-wrap tokens">
        <table class="list">
          <thead><tr><th>用途</th><th class="hide-sp">トークン</th><th>範囲</th><th>有効期限</th><th>最終使用</th><th></th></tr></thead>
          <tbody>
            <tr v-for="t in s.tokens" :key="t.id">
              <td>{{ t.name }}<div class="muted small">{{ t.createdBy.map(_.name).getOrElse("") }} ・ {{ Fmt.ago(t.createdAt) }}</div></td>
              <td class="hide-sp"><code>{{ t.prefix }}…</code></td>
              <td class="small"><code>{{ scope(t) }}</code><div :class='if (t.canWrite) "warn" else "muted"'>{{ access(t) }}</div></td>
              <td class="small nowrap"><span :class="Fmt.expiry(t.expiresAt)._2">{{ Fmt.expiry(t.expiresAt)._1 }}</span></td>
              <td class="small nowrap" :title="t.lastUsedAt.map(Fmt.dateTime).getOrElse(&quot;&quot;)">{{ t.lastUsedAt.map(Fmt.ago).getOrElse("未使用") }}</td>
              <td><button class="danger small" @click="revoke(s, props, t)">失効</button></td>
            </tr>
            <tr v-if="s.tokens.mapC(_.isEmpty)"><td colspan="6" class="muted">発行済みのアクセストークンはありません</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <section v-if="isAdmin(s)" id="deleted" class="panel">
      <div class="row"><h2 class="grow">消したシークレット</h2><button class="small" @click="loadDeleted(s, props)">読み直す</button></div>
      <p class="muted small">消してから {{ Rules.DeletedKeepDays }} 日の間は、値と版の履歴ごと戻せます。同じパスのシークレットが今あるときは、それを消してから戻してください。</p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>パス</th><th>消した日時</th><th>戻せる期限</th><th></th></tr></thead>
          <tbody>
            <tr v-for="x in s.deleted" :key="x.id">
              <td><code>{{ x.path }}</code><div class="muted small">{{ x.description }}</div></td>
              <td class="small nowrap" :title="Fmt.dateTime(x.deletedAt)">{{ Fmt.ago(x.deletedAt) }}</td>
              <td class="small nowrap">{{ Fmt.dateTime(x.purgeAt) }}</td>
              <td class="actions"><button class="small" @click="undelete(s, props, x)" :aria-label='s"${x.path} を戻す"'>戻す</button></td>
            </tr>
            <tr v-if="s.deleted.mapC(_.isEmpty)"><td colspan="4" class="muted">戻せるシークレットはありません</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <section v-if="isAdmin(s)" id="audit" class="panel">
      <div class="row"><h2 class="grow">監査ログ</h2><button class="small" @click="loadAudit(s, props)">読み直す</button></div>
      <p class="muted small">値を見た・取り出した・変えた記録です（値そのものは残しません）。新しい順に 200 件まで。</p>
      <AuditTable :rows="s.audit.v" :loaded="s.auditLoaded.v" />
    </section>

    <section v-if="isAdmin(s)" id="rotate" class="panel">
      <h2>金庫の鍵を作り直す</h2>
      <p class="muted small">この金庫の値を暗号化している鍵を新しく作り、すべての版を暗号化し直します。親鍵（MASTER_KEY）が漏れたときは、親鍵を入れ替えた後にこれを行ってください。
        それでも、漏れた時点のデータベースの写しにある値は読まれるおそれがあるので、大切な値は値そのものも作り直してください。</p>
      <button @click="rotateKey(props)">金庫の鍵を作り直す</button>
    </section>

    <section v-if="isAdmin(s)" id="danger" class="panel danger-zone">
      <h2>金庫を消す</h2>
      <p class="muted small">シークレット・版の履歴・アクセストークンをまとめて消します。消した後、{{ Rules.DeletedKeepDays }} 日の間は、金庫の管理者（システム管理者を含む）が金庫の一覧から戻せます（失効したアクセストークンは戻りません）。</p>
      <button class="danger" @click="deleteVault(s, props)">金庫「{{ props.name }}」を消す</button>
    </section>
  </div>
</template>

<style scoped>
.head { gap: .5rem; flex-wrap: wrap; }
.jump { display: flex; gap: .3rem; flex-wrap: wrap; margin: -.3rem 0 .8rem; }
.roles { margin: .2rem 0 .5rem; padding-left: 1.2rem; }
.actions { text-align: right; }
.add { margin-top: .8rem; display: flex; flex-direction: column; gap: .6rem; }
.add p { margin: 0; }
.opts { margin: .5rem 0; gap: .8rem; }
.tokens { margin-top: 1rem; }
.tokens td:first-child { min-width: 8rem; }
.warn { color: var(--warn); }
.danger-zone { border-color: var(--danger); }
textarea { width: 100%; }
</style>
