<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import stoutouwai.shared.*
import org.scalajs.dom

import java.nio.charset.StandardCharsets.UTF_8
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.{Failure, Success}

// 金庫の中身: シークレットの一覧（フォルダーごと）・追加・値の表示とコピー・値の変更・版の履歴と復元・削除
case class Props(name: String)

case class State(vault: RV[Option[VaultDto]] = RV(None),
                 secrets: RV[List[SecretDto]] = RV(Nil),
                 loaded: RV[Boolean] = RV(false),
                 missing: RV[Boolean] = RV(false),
                 q: RV[String] = RV(""),
                 closed: RV[Set[String]] = RV(Set.empty),
                 help: RV[Boolean] = RV(false),
                 // 表示中の値（パス → (値, 隠す時刻)）
                 shown: RV[Map[String, (String, Double)]] = RV(Map.empty),
                 now: RV[Double] = RV(js.Date.now()),
                 // 追加・変更の画面（None なら閉じている. Some("") なら新しいシークレット）
                 editing: RV[Option[String]] = RV(None),
                 path: RV[String] = RV(""),
                 value: RV[String] = RV(""),
                 description: RV[String] = RV(""),
                 masked: RV[Boolean] = RV(true),
                 generate: RV[Boolean] = RV(false),
                 genLength: RV[String] = RV("32"),
                 genCharset: RV[String] = RV("alnum"),
                 save: ActionState = useAction(),
                 // 版の履歴の画面
                 history: RV[Option[String]] = RV(None),
                 versions: RV[List[VersionDto]] = RV(Nil),
                 oldValue: RV[Option[(Int, String)]] = RV(None))

/** 表示した値を隠すまでの時間. */
val RevealMs = 30000.0

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(props.name)
  load(s, props)
  // 時間が来たら隠す（表示中の値があるときだけ時刻を進める）. 別のタブ・アプリに移ったら、すぐに全部隠す
  useInterval(1000) {
    if (s.shown.v.nonEmpty) {
      s.now := js.Date.now()
      if (s.shown.v.exists(_._2._2 <= s.now.v)) s.shown := s.shown.v.filter(_._2._2 > s.now.v)
    }
  }
  useEventListener[dom.Event](dom.document, "visibilitychange") { _ =>
    if (dom.document.visibilityState == dom.VisibilityState.hidden) { s.shown := Map.empty; s.oldValue := None }
  }
  // 「/」で絞り込みの欄へ
  useEventListener[dom.KeyboardEvent](dom.document, "keydown") { e =>
    if (e.key == "/" && !Dom.isTyping(e) && s.editing.v.isEmpty && s.history.v.isEmpty) {
      e.preventDefault()
      Option(dom.document.getElementById("vault-q")).foreach(_.asInstanceOf[dom.HTMLElement].focus())
    }
  }
  LeaveGuard.install(() => s.editing.v.isDefined && s.value.v.nonEmpty, "入力した値を保存していません。捨てて移りますか？")
}

def load(s: State, props: Props): Unit =
  Api.vault(props.name).onComplete {
    case Success(v) =>
      s.vault := Some(v)
      Toasts.report(Api.secrets(props.name)) { xs => s.secrets := xs; s.loaded := true }
    case Failure(_) => s.missing := true
  }

def reload(s: State, props: Props): Unit = Toasts.report(Api.secrets(props.name))(s.secrets := _)

def role(s: State) = s.vault.mapC(_.map(_.role).getOrElse(VaultRole.Read))
def canWrite(s: State) = role(s).mapC(r => VaultRole.atLeast(r, VaultRole.Write))
def canAdmin(s: State) = role(s).mapC(_ == VaultRole.Admin)
def description(s: State) = s.vault.mapC(_.map(_.description).getOrElse(""))

def matches(q: String, x: SecretDto): Boolean = q.isEmpty || x.path.toLowerCase.contains(q) || x.description.toLowerCase.contains(q)

/** 絞り込んだシークレットを、フォルダーごとにまとめる. */
def groups(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  s.secrets.v.filter(matches(q, _)).groupBy(x => Rules.folder(x.path)).toList.sortBy(_._1)
}

def count(s: State) = computed {
  val n = groups(s).v.map(_._2.size).sum
  if (s.q.v.trim.isEmpty) s"$n 件" else s"$n 件 / ${s.secrets.v.size} 件"
}

def leaf(path: String): String = path.drop(Rules.folder(path).length)
def folderLabel(f: String): String = if (f.isEmpty) "（フォルダーなし）" else f
def isClosed(s: State, f: String) = s.closed.mapC(_.contains(f))
def toggle(s: State, f: String): Unit = s.closed := (if (s.closed.v(f)) s.closed.v - f else s.closed.v + f)

// ---------------------------------------------------------------- 値の表示とコピー

def isShown(s: State, path: String) = s.shown.mapC(_.contains(path))
def shownValue(s: State, path: String) = s.shown.mapC(_.get(path).map(_._1).getOrElse(""))
def secondsLeft(s: State, path: String) =
  computed(s.shown.v.get(path).map(x => math.max(0, math.ceil((x._2 - s.now.v) / 1000).toInt)).getOrElse(0))

def reveal(s: State, props: Props, path: String): Unit =
  Toasts.report(Api.secret(props.name, path)) { v =>
    s.now := js.Date.now()
    s.shown := s.shown.v.updated(path, v.value -> (js.Date.now() + RevealMs))
  }

def hide(s: State, path: String): Unit = s.shown := s.shown.v - path

/** 表示中ならその値を、そうでなければ取り出してコピーする. */
def copy(s: State, props: Props, path: String): Unit = s.shown.v.get(path) match {
  case Some((v, _)) => copySecret(v, s"$path の値")
  case None => Toasts.report(Api.secret(props.name, path))(v => copySecret(v.value, s"$path の値"))
}

/** 値をコピーし、RevealMs たったらクリップボードを空にする（ほかのアプリに貼り付けたまま残さない）. */
def copySecret(value: String, what: String): Unit = {
  Dom.copy(value, s"$what をコピーしました（${(RevealMs / 1000).toInt} 秒後にクリップボードを空にします）")
  js.timers.setTimeout(RevealMs) {
    // タブが前面にないと書けないことがある（そのときは何もしない）
    scala.util.Try(dom.window.navigator.clipboard.writeText("").toFuture.failed.foreach(_ => ()))
  }
}

// ---------------------------------------------------------------- 追加・変更

def openNew(s: State, folder: String = ""): Unit = {
  val q = s.q.v.trim
  s.path := (if (folder.nonEmpty) folder else if (Rules.secretPath(q) && !s.secrets.v.exists(_.path == q)) q else "")
  s.value := ""; s.description := ""; s.generate := false; s.masked := true; s.save.error := None
  s.editing := Some("")
}

def openEdit(s: State, x: SecretDto): Unit = {
  s.path := x.path; s.value := ""; s.description := x.description; s.generate := false; s.masked := true; s.save.error := None
  s.editing := Some(x.path)
}

def closeEdit(s: State): Unit =
  if (s.value.v.isEmpty) s.editing := None
  else Dialog.confirm("入力した値を捨てて閉じますか？", "捨てる")({ s.value := ""; s.editing := None })

def isNew(s: State) = s.editing.mapC(_.contains(""))
def pathOk(s: State) = s.path.mapC(p => p.trim.isEmpty || Rules.secretPath(p.trim))
/** 新しいシークレットのパスが、すでにあるもの. */
def taken(s: State) = computed(s.editing.v.contains("") && s.secrets.v.exists(_.path == s.path.v.trim))
def bytes(s: State) = s.value.mapC(_.getBytes(UTF_8).length)
def tooLarge(s: State) = bytes(s).mapC(_ > Rules.MaxValueBytes)
def edgeSpace(s: State) = s.value.mapC(v => v.nonEmpty && v != v.trim)
def canSave(s: State) = computed {
  val p = s.path.v.trim
  p.nonEmpty && Rules.secretPath(p) && !tooLarge(s).v && !s.save.busy.v &&
  (s.generate.v || !s.editing.v.contains("") || s.value.v.nonEmpty)
}

def save(s: State, props: Props): Unit = if (canSave(s).v) {
  val newOne = s.editing.v.contains("")
  val gen = Option.when(s.generate.v)(GenerateReq(s.genLength.v.toIntOption.getOrElse(32), s.genCharset.v))
  // 変更の画面で値を空のままにしたら、説明だけを変える
  val value = Option.when(!s.generate.v && (newOne || s.value.v.nonEmpty))(s.value.v)
  val path = s.path.v.trim
  // 追加の画面ですでにあるパスを選び、説明を空のままにしたときは、今の説明を残す
  val desc = Some(s.description.v).filterNot(d => d.trim.isEmpty && taken(s).v)
  s.save.run(Api.putSecret(props.name, path, PutSecretReq(value, gen, desc))).foreach { x =>
    s.value := ""; s.editing := None
    hide(s, path)
    val text =
      if (newOne && x.version == 1) s"$path を作りました"
      else if (value.isEmpty && gen.isEmpty) s"$path の説明を保存しました"
      else s"$path を保存しました（版 ${x.version}）"
    // 作った値（とくにランダムに作った値）は、その場で確かめられるように
    Toasts.show(text, action = Option.when(value.nonEmpty || gen.nonEmpty)("表示" -> (() => reveal(s, props, path))))
    reload(s, props)
  }
}

def remove(s: State, props: Props, x: SecretDto): Unit =
  Dialog.confirm(s"${x.path} を消しますか？ 使っているサーバー・CI は値を取り出せなくなります。（${Rules.DeletedKeepDays} 日の間は、金庫の管理者が設定の画面から戻せます。過ぎると版の履歴ごと完全に消えます）", "消す") {
    Toasts.report(Api.deleteSecret(props.name, x.path)) { _ => hide(s, x.path); Toasts.show(s"${x.path} を消しました"); reload(s, props) }
  }

// ---------------------------------------------------------------- 版の履歴

def openHistory(s: State, props: Props, path: String): Unit = {
  s.oldValue := None; s.versions := Nil; s.history := Some(path)
  Toasts.report(Api.versions(props.name, path))(s.versions := _)
}

def historyPath(s: State) = s.history.mapC(_.getOrElse(""))

def showVersion(s: State, props: Props, v: VersionDto): Unit = s.history.v.foreach { path =>
  Toasts.report(Api.secret(props.name, path, Some(v.version)))(x => s.oldValue := Some(v.version -> x.value))
}

def oldVersion(s: State) = s.oldValue.mapC(_.map(_._1.toString).getOrElse(""))
def oldText(s: State) = s.oldValue.mapC(_.map(_._2).getOrElse(""))

def restore(s: State, props: Props, v: VersionDto): Unit = s.history.v.foreach { path =>
  Dialog.confirm(s"$path を 版 ${v.version} の値に戻しますか？（その値で新しい版を作ります。今の値も履歴に残ります）", "戻す", danger = false) {
    Toasts.report(Api.restore(props.name, path, v.version)) { x =>
      Toasts.show(s"$path を 版 ${v.version} の値に戻しました（版 ${x.version}）"); s.history := None; hide(s, path); reload(s, props)
    }
  }
}

/** 前の版を消す（誤って入れた値・漏れた値. 金庫の管理の役割だけ）. */
def deleteVersion(s: State, props: Props, v: VersionDto): Unit = s.history.v.foreach { path =>
  Dialog.confirm(s"$path の 版 ${v.version} を消しますか？ 消した版の値は二度と見られず、戻せません。", "消す") {
    Toasts.report(Api.deleteVersion(props.name, path, v.version)) { _ =>
      Toasts.show(s"$path の 版 ${v.version} を消しました")
      if (s.oldValue.v.exists(_._1 == v.version)) s.oldValue := None
      Toasts.report(Api.versions(props.name, path))(s.versions := _)
    }
  }
}

def charsets: List[(String, String)] =
  List("alnum" -> "英数字", "symbols" -> "英数字と記号", "hex" -> "16進数", "base64url" -> "base64url")

// ---------------------------------------------------------------- 取り出し方

def origin: String = dom.window.location.origin
def curlOne(props: Props) = s"curl -fsS -H \"Authorization: Bearer $$TOKEN\" $origin/api/vaults/${props.name}/secrets/<パス>"
def curlEnv(props: Props) = s"curl -fsS -H \"Authorization: Bearer $$TOKEN\" \"$origin/api/vaults/${props.name}/env?prefix=prod/&format=dotenv\" > .env"
</script>

<template>
  <div class="page">
    <div v-if="s.missing" class="empty">
      <p>金庫「{{ props.name }}」は見つかりません。</p>
      <p class="muted small">名前が違うか、この金庫のメンバーではありません。メンバーになるには、金庫の管理者に頼んでください。</p>
      <p><RouterLink to="/" class="btn">金庫の一覧へ</RouterLink></p>
    </div>
    <div v-else>
      <div class="row head">
        <RouterLink to="/" class="muted">金庫</RouterLink><span class="muted">/</span>
        <h1 class="name">{{ props.name }}</h1>
        <span class="badge" title="この金庫でのあなたの役割">{{ VaultRole.label(role(s).v) }}</span>
        <RouterLink :to="Paths.vaultSettings(props.name)" class="btn">{{ if (canAdmin(s).v) "設定・メンバー・トークン" else "メンバー" }}</RouterLink>
      </div>
      <p v-if="description(s).v.nonEmpty" class="muted desc">{{ description(s) }}</p>

      <div class="row tools">
        <input id="vault-q" type="search" v-model="s.q" placeholder="パス・説明で絞り込み（/ キー）" class="grow search" aria-label="パス・説明で絞り込み" @keydown.esc='s.q := ""'>
        <span class="muted small nowrap">{{ count(s) }}</span>
        <button class="ghost small" @click="s.help := !s.help.v" :aria-expanded="s.help.v.toString">取り出し方</button>
        <button v-if="canWrite(s)" class="primary" @click="openNew(s)">シークレットを追加</button>
      </div>

      <div v-if="s.help" class="panel help">
        <h3>サーバー・CI から取り出す</h3>
        <ol class="small">
          <li v-if="canAdmin(s)"><RouterLink :to="Paths.vaultSettings(props.name)">設定</RouterLink>の「アクセストークン」で、使う場所ごとにトークンを発行します（パスの接頭辞で範囲を絞れます）。</li>
          <li v-else>金庫の管理者に、アクセストークンを発行してもらいます（パスの接頭辞で範囲を絞れます）。</li>
          <li>1つだけ取り出す: <code class="copyable">{{ curlOne(props) }}</code></li>
          <li>接頭辞の下をまとめて .env に: <code class="copyable">{{ curlEnv(props) }}</code>（<code>format</code> は <code>dotenv</code>・<code>systemd</code>・<code>shell</code>・<code>json</code>）</li>
        </ol>
        <p class="muted small">まとめて取り出すと、接頭辞を除いて / を _ にした名前になります（<code>prod/db/PASSWORD</code> → <code>db_PASSWORD</code>）。</p>
      </div>

      <div v-for="g in groups(s)" :key="g._1" class="panel folder">
        <div class="row folder-head">
          <button class="ghost small fold" @click="toggle(s, g._1)" :aria-expanded="(!isClosed(s, g._1).v).toString">
            {{ if (isClosed(s, g._1).v) "▸" else "▾" }} <code>{{ folderLabel(g._1) }}</code>
          </button>
          <span class="muted small grow">{{ g._2.size }} 件</span>
          <button v-if="canWrite(s).v && g._1.nonEmpty" class="ghost small" @click="openNew(s, g._1)" :title='s"${g._1} にシークレットを追加"'>＋ ここに追加</button>
        </div>
        <div v-if="!isClosed(s, g._1).v" class="table-wrap">
          <table class="list">
            <tbody>
              <tr v-for="x in g._2" :key="x.path">
                <td class="path">
                  <code class="key copy-path" :title='s"${x.path}（クリックでパスをコピー）"' @click='Dom.copy(x.path, s"パス ${x.path} をコピーしました")'>{{ leaf(x.path) }}</code>
                  <div v-if="x.description.nonEmpty" class="muted small">{{ x.description }}</div>
                </td>
                <td class="value">
                  <div v-if="isShown(s, x.path)">
                    <code class="secret">{{ shownValue(s, x.path) }}</code>
                    <div class="muted tiny">{{ secondsLeft(s, x.path) }} 秒後に隠します</div>
                  </div>
                  <span v-else class="muted mask" aria-label="隠しています">••••••••</span>
                </td>
                <td class="small muted nowrap meta" :title="Fmt.dateTime(x.updatedAt)">版 {{ x.version }} ・ {{ Fmt.ago(x.updatedAt) }}<span v-if="x.updatedBy.isDefined"> ・ {{ x.updatedBy.getOrElse("") }}</span></td>
                <td class="nowrap actions">
                  <button v-if="isShown(s, x.path)" class="small" @click="hide(s, x.path)">隠す</button>
                  <button v-else class="small" @click="reveal(s, props, x.path)">表示</button>
                  <button class="small" @click="copy(s, props, x.path)">コピー</button>
                  <button class="small" @click="openHistory(s, props, x.path)" title="版の履歴・前の値に戻す">履歴</button>
                  <button v-if="canWrite(s)" class="small" @click="openEdit(s, x)">変更</button>
                  <button v-if="canWrite(s)" class="small danger" @click="remove(s, props, x)">削除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
      <p v-if="!s.loaded.v" class="muted">読み込み中…</p>
      <div v-if="s.loaded.v && s.secrets.v.isEmpty" class="empty">
        <p>シークレットはまだありません。</p>
        <p v-if="canWrite(s)" class="muted small">「シークレットを追加」から入れてください。パスを <code>prod/DB_PASSWORD</code> のように / で区切ると、フォルダーごとに並びます。</p>
      </div>
      <p v-if="s.loaded.v && s.secrets.v.nonEmpty && groups(s).v.isEmpty" class="empty">「{{ s.q }}」に合うシークレットはありません。</p>
      <p class="muted small">値を表示・コピーしたこと、取り出したことは監査ログに残ります。表示した値は 30 秒たつか、別のタブに移ると隠れます。コピーした値は 30 秒後にクリップボードから消します。</p>
    </div>

    <Modal v-if="s.editing.mapC(_.isDefined)" :onClose="_ => closeEdit(s)" :wide="true">
      <form @submit.prevent="save(s, props)">
        <h2>{{ if (isNew(s).v) "シークレットを追加" else "シークレットを変更" }}</h2>
        <label class="field"><span>パス（英数字と _ . - を / で区切る。例: prod/DB_PASSWORD）</span>
          <input type="text" v-model="s.path" :disabled="!isNew(s).v" maxlength="200" placeholder="prod/DB_PASSWORD" required autocomplete="off" spellcheck="false" class="mono" v-focus>
        </label>
        <p v-if="!pathOk(s).v" class="error small">パスは、英数字と _ . - の区切りを / でつないでください（先頭・末尾の / と、空の区切りは使えません）</p>
        <p v-if="taken(s)" class="warn small">このパスはすでにあります。保存すると、新しい値で版が1つ増えます。</p>
        <label class="check"><input type="checkbox" v-model="s.generate"> ランダムな値を作る（パスワード・鍵など）</label>
        <div v-if="s.generate" class="row gen">
          <label class="small">長さ <input type="number" v-model="s.genLength" min="8" max="1024" class="num"></label>
          <select v-model="s.genCharset" aria-label="文字の種類"><option v-for="c in charsets" :value="c._1">{{ c._2 }}</option></select>
          <span class="muted small">作った値は、保存した後に「表示」で見られます。</span>
        </div>
        <div v-else class="field">
          <div class="row"><span class="grow">{{ if (isNew(s).v) "値" else "新しい値（空のままなら、説明だけを変えます）" }}</span>
            <label class="check small"><input type="checkbox" v-model="s.masked"> 入力を隠す</label></div>
          <textarea v-model="s.value" rows="4" :class='if (s.masked.v) "mono masked" else "mono"' spellcheck="false" autocomplete="off" aria-label="値"></textarea>
          <div class="row small">
            <span v-if="edgeSpace(s)" class="warn grow">値の前後に空白か改行があります（そのまま保存します） <button type="button" class="small" @click="s.value := s.value.v.trim">取り除く</button></span>
            <span v-else class="grow"></span>
            <span :class='if (tooLarge(s).v) "error" else "muted"'>{{ bytes(s) }} / {{ Rules.MaxValueBytes }} バイト</span>
          </div>
        </div>
        <label class="field"><span>説明（任意）</span>
          <input type="text" v-model="s.description" maxlength="1000" placeholder="何の値か・どこで使うか・だれが管理しているか">
        </label>
        <p v-if="s.save.failed" class="error">{{ s.save.errorMessage }}</p>
        <div class="row right">
          <button type="button" @click="closeEdit(s)">やめる</button>
          <button type="submit" class="primary" :disabled="!canSave(s).v">{{ if (s.save.busy.v) "保存中…" else "保存" }}</button>
        </div>
      </form>
    </Modal>

    <Modal v-if="s.history.mapC(_.isDefined)" :onClose="_ => s.history := None" :wide="true">
      <h2>版の履歴: <code>{{ historyPath(s) }}</code></h2>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>版</th><th>日時</th><th>変えた人</th><th></th></tr></thead>
          <tbody>
            <tr v-for="v in s.versions" :key="v.version">
              <td class="nowrap">{{ v.version }} <span v-if="v.current" class="badge ok">今の版</span></td>
              <td class="small nowrap" :title="Fmt.ago(v.createdAt)">{{ Fmt.dateTime(v.createdAt) }}</td>
              <td class="small">{{ v.createdBy.getOrElse("") }}</td>
              <td class="nowrap actions">
                <button class="small" @click="showVersion(s, props, v)">表示</button>
                <button v-if="canWrite(s).v && !v.current" class="small" @click="restore(s, props, v)">この版に戻す</button>
                <button v-if="canAdmin(s).v && !v.current" class="small danger" @click="deleteVersion(s, props, v)">消す</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="s.oldValue.mapC(_.isDefined)" class="old">
        <div class="row"><span class="small muted grow">版 {{ oldVersion(s) }} の値</span>
          <button class="small" @click='copySecret(oldText(s).v, s"版 ${oldVersion(s).v} の値")'>コピー</button>
          <button class="small" @click="s.oldValue := None">隠す</button></div>
        <code class="secret">{{ oldText(s) }}</code>
      </div>
      <div class="row right"><button @click="s.history := None">閉じる</button></div>
    </Modal>
  </div>
</template>

<style scoped>
.head { gap: .5rem; flex-wrap: wrap; }
.name { word-break: break-all; flex: 1 1 8rem; min-width: 6rem; }
.desc { white-space: pre-wrap; }
.tools { margin: .8rem 0; gap: .6rem; flex-wrap: wrap; }
.help h3 { margin: 0 0 .4rem; font-size: 1rem; }
.help li { margin: .3rem 0; }
.folder { padding: .4rem .8rem .6rem; margin-bottom: .8rem; }
.folder-head { margin: .1rem 0 .3rem; gap: .4rem; }
.fold { padding: .15rem .4rem; }
.path { width: 30%; word-break: break-all; }
.copy-path { cursor: copy; color: var(--fg); white-space: normal; }
.copy-path:hover { text-decoration: underline dotted; }
.value { width: 35%; }
.secret { display: block; background: var(--code-bg); padding: .2rem .4rem; border-radius: 4px; white-space: pre-wrap; word-break: break-all; font-size: .82rem; max-height: 9rem; overflow: auto; }
.tiny { font-size: .7rem; margin-top: .15rem; }
.mask { letter-spacing: .1em; }
.actions { text-align: right; }
.actions button { margin-left: .2rem; }
.gen { gap: 1rem; margin: .4rem 0 .8rem; flex-wrap: wrap; }
.num { width: 6rem; }
.masked { -webkit-text-security: disc; }
.warn { color: var(--warn); }
.old { margin-top: .8rem; }
@media (max-width: 720px) {
  .search { flex: 1 1 100%; }
  .path, .value { width: auto; }
  .meta { display: none; }
  .list tr { display: grid; grid-template-columns: 1fr; }
  .actions { text-align: left; }
  .actions button { margin: .15rem .2rem 0 0; }
}
</style>
