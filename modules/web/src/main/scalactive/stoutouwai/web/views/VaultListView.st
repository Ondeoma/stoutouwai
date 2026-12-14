<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import stoutouwai.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 金庫の一覧と作成・消した金庫を戻す
case class State(vaults: RV[List[VaultDto]] = RV(Nil),
                 loaded: RV[Boolean] = RV(false),
                 q: RV[String] = RV(""),
                 sort: RV[String] = RV(Prefs.get("vaultSort", "name")),
                 role: RV[String] = RV(""),
                 creating: RV[Boolean] = RV(false),
                 name: RV[String] = RV(""),
                 description: RV[String] = RV(""),
                 create: ActionState = useAction(),
                 // 戻せる金庫（自分が管理の役割を持つもの）
                 deleted: RV[List[DeletedVaultDto]] = RV(Nil))

def initState() = State()

def mounted(s: State): Unit = { pageTitle("金庫"); load(s) }

def load(s: State): Unit = {
  Toasts.report(Api.vaults()) { vs => s.vaults := vs; s.loaded := true }
  Toasts.report(Api.deletedVaults())(s.deleted := _)
}

def undelete(s: State, d: DeletedVaultDto): Unit =
  Dialog.confirm(s"金庫「${d.name}」を戻しますか？ シークレット・版の履歴・メンバーが戻ります。失効したアクセストークンは戻らないので、必要なら発行し直してください。", "戻す", danger = false) {
    Toasts.report(Api.undeleteVault(d.id)) { v => Toasts.show(s"金庫「${v.name}」を戻しました"); load(s) }
  }

def shown(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  val xs = s.vaults.v.filter(v =>
    (q.isEmpty || v.name.contains(q) || v.description.toLowerCase.contains(q)) && (s.role.v.isEmpty || v.role == s.role.v)
  )
  s.sort.v match {
    case "updated" => xs.sortBy(v => -v.updatedAt.toDate.getTime())
    case "secrets" => xs.sortBy(v => (-v.secrets, v.name))
    case _ => xs.sortBy(_.name)
  }
}

def sorts: List[(String, String)] = List("name" -> "名前の順", "updated" -> "更新が新しい順", "secrets" -> "シークレットが多い順")

def setSort(s: State, v: String): Unit = { s.sort := v; Prefs.set("vaultSort", v) }

/** 絞り込みで 1 つだけになったら、Enter で開く. */
def openFirst(s: State): Unit = shown(s).v match {
  case List(v) => Router.go(Paths.vault(v.name))
  case _ => ()
}

/** 名前は英小文字・数字・ハイフン. 大文字は小文字に、空白と _ はハイフンにして入れる. */
def normalize(n: String): String = n.toLowerCase.map(c => if (c == ' ' || c == '_') '-' else c)

def nameOk(s: State) = s.name.mapC(n => n.isEmpty || Rules.vaultName(n))
def nameTaken(s: State) = computed(s.vaults.v.exists(_.name == s.name.v.trim))

def openCreate(s: State): Unit = {
  val q = normalize(s.q.v.trim)
  s.name := (if (Rules.vaultName(q)) q else "")
  s.description := ""; s.create.error := None; s.creating := true
}

def create(s: State): Unit = if (Rules.vaultName(s.name.v.trim) && !s.create.busy.v)
  s.create.run(Api.createVault(s.name.v.trim, s.description.v)).foreach { v =>
    s.creating := false; s.name := ""; s.description := ""
    Toasts.show(s"金庫「${v.name}」を作りました。シークレットを追加し、設定でメンバーを加えてください")
    Router.go(Paths.vault(v.name))
  }

def roleClass(r: String): String = if (r == VaultRole.Admin) "badge ok" else "badge"
</script>

<template>
  <div class="page">
    <div class="row head">
      <h1 class="grow">金庫</h1>
      <button class="primary" @click="openCreate(s)">金庫を作る</button>
    </div>
    <p class="muted small">金庫は、シークレット（パスワード・API キー・証明書などの秘密の値）をまとめて預ける単位です。
      金庫ごとにメンバーと役割（読み取り・書き込み・管理）を決めます。</p>

    <div v-if="s.vaults.mapC(_.nonEmpty)" class="row tools">
      <input type="search" v-model="s.q" placeholder="名前・説明で絞り込み（1つだけなら Enter で開く）" class="grow" aria-label="名前・説明で絞り込み"
        @keydown.enter="openFirst(s)" @keydown.esc='s.q := ""'>
      <select v-model="s.role" aria-label="役割で絞り込み">
        <option value="">すべての役割</option>
        <option v-for="r in VaultRole.all.reverse" :value="r">{{ VaultRole.label(r) }}</option>
      </select>
      <select @change="setSort(s, Dom.value(event))" aria-label="並べ方">
        <option v-for="o in sorts" :value="o._1" :selected="s.sort.v == o._1">{{ o._2 }}</option>
      </select>
    </div>

    <div class="grid">
      <RouterLink v-for="v in shown(s)" :key="v.id" :to="Paths.vault(v.name)" class="card vault">
        <div class="row"><b class="grow name">{{ v.name }}</b><span :class="roleClass(v.role)">{{ VaultRole.label(v.role) }}</span></div>
        <div class="muted small desc">{{ if (v.description.isEmpty) "（説明なし）" else v.description }}</div>
        <div class="muted small" :title="Fmt.dateTime(v.updatedAt)">シークレット {{ v.secrets }} 件 ・ 更新 {{ Fmt.ago(v.updatedAt) }}</div>
      </RouterLink>
    </div>
    <p v-if="!s.loaded.v" class="muted">読み込み中…</p>
    <p v-if="s.loaded.v && s.vaults.v.nonEmpty && shown(s).v.isEmpty" class="empty">条件に合う金庫はありません。</p>
    <div v-if="s.loaded.v && s.vaults.v.isEmpty" class="empty start">
      <p><b>使える金庫はまだありません。</b></p>
      <ol class="small">
        <li>「金庫を作る」で、サービスやチームごとに金庫を作ります（例: <code>skea</code>・<code>infra</code>）。</li>
        <li>金庫に、パスワードや API キーを <code>prod/DB_PASSWORD</code> のようなパスで入れます。</li>
        <li>金庫の設定で、メンバーを加えたり、サーバー・CI 用のアクセストークンを発行したりします。</li>
      </ol>
      <p class="muted small">ほかの人の金庫を使うときは、その金庫の管理者にメンバーに加えてもらってください。</p>
    </div>

    <details v-if="s.deleted.mapC(_.nonEmpty)" class="deleted">
      <summary>消した金庫（{{ s.deleted.mapC(_.size) }}）</summary>
      <p class="muted small">消してから {{ Rules.DeletedKeepDays }} 日の間は、管理の役割の人が戻せます。同じ名前の金庫が今あるときは、それを消してから戻してください。</p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>名前</th><th>消した日時</th><th>戻せる期限</th><th></th></tr></thead>
          <tbody>
            <tr v-for="d in s.deleted" :key="d.id">
              <td><code>{{ d.name }}</code><div class="muted small">シークレット {{ d.secrets }} 件{{ if (d.description.isEmpty) "" else " ・ " + d.description }}</div></td>
              <td class="small nowrap" :title="Fmt.dateTime(d.deletedAt)">{{ Fmt.ago(d.deletedAt) }}</td>
              <td class="small nowrap">{{ Fmt.dateTime(d.purgeAt) }}</td>
              <td class="actions"><button class="small" @click="undelete(s, d)" :aria-label='s"${d.name} を戻す"'>戻す</button></td>
            </tr>
          </tbody>
        </table>
      </div>
    </details>

    <Modal v-if="s.creating" :onClose="_ => s.creating := false">
      <form @submit.prevent="create(s)">
        <h2>金庫を作る</h2>
        <label class="field"><span>名前（英小文字・数字・ハイフン。API の URL に使い、あとから変えられません）</span>
          <input type="text" :value="s.name.v" @input="s.name := normalize(Dom.value(event))" placeholder="例: skea・infra" maxlength="63" v-focus required class="mono" autocomplete="off" spellcheck="false">
        </label>
        <p v-if="!nameOk(s).v" class="error small">英小文字・数字・ハイフンで、先頭と末尾は英小文字か数字にしてください</p>
        <p v-if="nameTaken(s)" class="error small">この名前の金庫はすでにあります</p>
        <label class="field"><span>説明（任意）</span>
          <textarea v-model="s.description" rows="3" maxlength="1000" placeholder="何のシークレットを入れるか・問い合わせ先"></textarea>
        </label>
        <p class="muted small">作った人が、この金庫の管理者になります。</p>
        <p v-if="s.create.failed" class="error">{{ s.create.errorMessage }}</p>
        <div class="row right">
          <button type="button" @click="s.creating := false">やめる</button>
          <button type="submit" class="primary" :disabled="s.name.v.trim.isEmpty || !nameOk(s).v || nameTaken(s).v || s.create.busy.v">作る</button>
        </div>
      </form>
    </Modal>
  </div>
</template>

<style scoped>
.head { gap: .6rem; flex-wrap: wrap; }
.tools { margin-top: .8rem; gap: .6rem; flex-wrap: wrap; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: .8rem; margin-top: 1rem; }
.vault { display: flex; flex-direction: column; gap: .35rem; color: inherit; text-decoration: none; }
.vault:hover, .vault:focus-visible { border-color: var(--accent); }
.name { word-break: break-all; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.desc { min-height: 1.2em; overflow: hidden; text-overflow: ellipsis; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.deleted { margin-top: 1.5rem; }
.deleted summary { cursor: pointer; }
.actions { text-align: right; }
.start { text-align: left; max-width: 640px; margin: 2rem auto; }
.start li { margin: .3rem 0; }
@media (max-width: 720px) { .tools input[type=search] { flex: 1 1 100%; } }
</style>
