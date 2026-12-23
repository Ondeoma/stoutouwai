<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import stoutouwai.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 金庫のメンバー（人・グループと役割）の欄. 金庫の設定と管理画面で使う. members は編集中、original は読み込んだときのメンバー.
// admin: 管理画面から（メンバーでない金庫も変えられる API を使い、自分を加えるボタンを出す）.
case class Props(name: String, members: RV[List[MemberDto]], original: RV[List[MemberDto]], canEdit: Boolean, onSaved: () => Unit, admin: Boolean = false)

case class State(group: RV[String] = RV(""), save: ActionState = useAction())

def initState(p: Props) = State()

def key(r: MemberDto): String = r.user.map(_.id.toString).orElse(r.group.map("g:" + _)).getOrElse("")
def label(r: MemberDto): String = r.user.map(_.name).orElse(r.group.map(g => s"グループ: $g")).getOrElse("")
def isPersonAdmin(r: MemberDto): Boolean = r.user.isDefined && r.role == VaultRole.Admin

def roles: List[(String, String)] = VaultRole.all.map(r => r -> VaultRole.label(r))
def roleHelp(r: String): String = r match {
  case VaultRole.Admin => "管理: メンバー・アクセストークン・金庫の設定を変える（書き込みもできる）"
  case VaultRole.Write => "書き込み: シークレットを追加・変更・削除する（読み取りもできる）"
  case _ => "読み取り: 値を見る・コピーする・取り出す"
}

def dirty(p: Props) = computed(p.members.v != p.original.v)
/** 管理者の人がいない（グループだけでは、だれも設定を変えられなくなるおそれがある）. */
def noAdmin(p: Props) = p.members.mapC(!_.exists(isPersonAdmin))
def myId: String = Store.myId.map(_.toString).getOrElse("")
def isMe(r: MemberDto): Boolean = r.user.exists(_.id.toString == myId)
/** 自分の管理の役割を外そうとしている（保存すると、設定を変えられなくなる）. */
def droppingSelf(p: Props) = computed(
  p.original.v.exists(r => isMe(r) && r.role == VaultRole.Admin) && !p.members.v.exists(r => isMe(r) && r.role == VaultRole.Admin)
)

/** 並べ方: 管理 → 書き込み → 読み取り、同じ役割の中は人 → グループ、名前の順. */
def sorted(p: Props) = p.members.mapC(_.sortBy(r => (-VaultRole.rank(r.role), r.user.isEmpty, label(r))))
def countOf(p: Props, role: String) = p.members.mapC(_.count(_.role == role))

def change(p: Props)(f: List[MemberDto] => List[MemberDto]): Unit = p.members := f(p.members.v)

def addUser(p: Props, u: UserBrief): Unit =
  if (p.members.v.exists(_.user.exists(_.id == u.id))) Toasts.show(s"${u.name} はもうメンバーです")
  else change(p)(_ :+ MemberDto(Some(u), None, VaultRole.Read))

def addGroup(s: State, p: Props): Unit = {
  val g = s.group.v.trim
  if (g.nonEmpty && p.members.v.exists(_.group.contains(g))) Toasts.show(s"グループ $g はもうメンバーです")
  else if (g.nonEmpty) change(p)(_ :+ MemberDto(None, Some(g), VaultRole.Read))
  s.group := ""
}

def setRole(p: Props, r: MemberDto, role: String): Unit = change(p)(_.map(x => if (key(x) == key(r)) x.copy(role = role) else x))
def removeRow(p: Props, r: MemberDto): Unit = change(p)(_.filterNot(x => key(x) == key(r)))
def exclude(p: Props) = p.members.mapC(_.flatMap(_.user.map(_.id.toString)))

def canAddMe(p: Props) = computed(p.admin && !p.members.v.exists(isMe))
def addMe(p: Props): Unit = Store.me.v.foreach(m => addUser(p, UserBrief(m.id, m.name, m.avatarUrl)))

def save(s: State, p: Props): Unit = {
  def go(): Unit = {
    val req = p.members.v.map(r => MemberReq(r.user.map(_.id), r.group, r.role))
    s.save.run(if (p.admin) Api.adminSetMembers(p.name, req) else Api.setMembers(p.name, req)).foreach { ms =>
      p.members := ms; p.original := ms
      Toasts.show("メンバーを保存しました")
      p.onSaved()
    }
  }
  if (droppingSelf(p).v)
    Dialog.confirm("あなたの「管理」の役割を外します。保存すると、この金庫の設定・メンバー・トークンを変えられなくなります。よろしいですか？", "外して保存")(go())
  else go()
}
</script>

<template>
  <div>
    <h2>メンバー <span class="muted small">管理 {{ countOf(props, VaultRole.Admin) }}・書き込み {{ countOf(props, VaultRole.Write) }}・読み取り {{ countOf(props, VaultRole.Read) }}</span></h2>
    <ul class="small muted roles">
      <li v-for="r in roles">{{ roleHelp(r._1) }}</li>
    </ul>
    <p class="muted small">グループは、ログインに使うサービス（{{ AppNames.of("sruru") }}）のグループ名です。ここに入っていない人には、システム管理者にも中身は見えません。</p>
    <div class="table-wrap">
      <table class="list">
        <tbody>
          <tr v-for="r in sorted(props)" :key="key(r)">
            <td><Avatar v-if="r.user.isDefined" :user="r.user.map(Fmt.person)" :size="22" /> {{ label(r) }} <span v-if="isMe(r)" class="badge">あなた</span><span v-if="r.user.exists(_.bot)" class="badge" title="サーバー・スクリプト用の利用者">サービス</span></td>
            <td class="nowrap">
              <select v-if="props.canEdit" @change="setRole(props, r, Dom.value(event))" :title="roleHelp(r.role)" :aria-label='s"${label(r)} の役割"'><option v-for="o in roles" :value="o._1" :selected="o._1 == r.role">{{ o._2 }}</option></select>
              <span v-else class="badge" :title="roleHelp(r.role)">{{ VaultRole.label(r.role) }}</span>
            </td>
            <td v-if="props.canEdit" class="actions"><button class="small" @click="removeRow(props, r)" :aria-label='s"${label(r)} を外す"'>外す</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="props.canEdit" class="add">
      <UserPicker :search="UserSearch.search" :hint="UserSearch.hint" :onPick="p => UserSearch(p).foreach(addUser(props, _))" :exclude="exclude(props).v" placeholder="人を名前で探して加える" />
      <button v-if="canAddMe(props)" class="small me" @click="addMe(props)">＋ 自分を加える</button>
      <form class="row" @submit.prevent="addGroup(s, props)">
        <input type="text" v-model="s.group" placeholder="グループ名（例: developers）" class="grow" maxlength="200" aria-label="加えるグループ名">
        <button type="submit" :disabled="s.group.v.trim.isEmpty">グループを加える</button>
      </form>
      <p class="muted small">加えた人・グループは「読み取り」から始まります。保存するまで反映されません。</p>
      <p v-if="noAdmin(props)" class="error small">「管理」の人が1人は必要です（グループだけでは保存できません）。</p>
      <p v-if="droppingSelf(props)" class="warn small">あなたの「管理」の役割を外そうとしています。保存すると、この画面の設定を変えられなくなります。</p>
      <p v-if="s.save.failed" class="error">{{ s.save.errorMessage }}</p>
      <div class="row right">
        <span v-if="dirty(props)" class="warn small grow">保存していない変更があります</span>
        <button :disabled="!dirty(props).v" @click="props.members := props.original.v">元に戻す</button>
        <button class="primary" :disabled="!dirty(props).v || noAdmin(props).v" @click="save(s, props)">メンバーを保存</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.roles { margin: .2rem 0 .5rem; padding-left: 1.2rem; }
.add { margin-top: .8rem; display: flex; flex-direction: column; gap: .6rem; }
.add p { margin: 0; }
.actions { text-align: right; }
.warn { color: var(--warn); }
.me { align-self: flex-start; }
</style>
