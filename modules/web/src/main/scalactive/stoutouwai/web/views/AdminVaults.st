<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*
import stoutouwai.shared.*


// 管理（システム管理者）: すべての金庫の名前とメンバー. メンバーでない金庫も扱える（シークレットの名前・値は出さない）.
case class State(vaults: RV[List[AdminVaultDto]] = RV(Nil), q: RV[String] = RV(""), hiddenOnly: RV[Boolean] = RV(false),
                 editing: RV[Option[AdminVaultDto]] = RV(None), members: RV[List[MemberDto]] = RV(Nil), original: RV[List[MemberDto]] = RV(Nil))

def initState() = State()

def load(s: State): Unit = Toasts.report(Api.adminVaults())(s.vaults := _)
def mounted(s: State): Unit = load(s)

def open(s: State, v: AdminVaultDto): Unit =
  Toasts.report(Api.adminMembers(v.name)) { ms => s.members := ms; s.original := ms; s.editing := Some(v) }

def undelete(s: State, v: AdminVaultDto): Unit =
  Dialog.confirm(s"金庫「${v.name}」を戻しますか？ 失効したアクセストークンは戻りません。", "戻す", danger = false) {
    Toasts.report(Api.adminUndelete(v.id)) { _ => Toasts.show(s"金庫「${v.name}」を戻しました"); load(s) }
  }

def shown(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  s.vaults.v.filter(v => (!s.hiddenOnly.v || !v.visible) && v.name.contains(q))
}
def live(v: AdminVaultDto): Boolean = v.deletedAt.isEmpty
</script>

<template>
  <div>
    <p class="muted small">メンバーでないものも含めた、すべての金庫です。シークレットは、メンバーにだけ見えます。
      中身を見る必要があるときは「メンバー」で自分を加えてください（変更は、その金庫の監査ログにも残ります）。</p>
    <div class="row filter">
      <input type="search" v-model="s.q" placeholder="名前で絞り込み" aria-label="名前で絞り込み" class="grow">
      <label class="small"><input type="checkbox" v-model="s.hiddenOnly"> 自分に見えないものだけ</label>
    </div>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>金庫</th><th>シークレット</th><th>メンバー</th><th></th></tr></thead>
        <tbody>
          <tr v-for="v in shown(s)" :key="v.id">
            <td><RouterLink v-if="live(v) && v.visible" :to="Paths.vault(v.name)">{{ v.name }}</RouterLink><span v-else>{{ v.name }}</span>
              <span v-if="!live(v)" class="badge danger">消した金庫</span><span v-if="!v.visible" class="badge">自分には見えない</span><span v-if="v.admins == 0" class="badge warn">管理する人がいない</span></td>
            <td class="small">{{ v.secrets }} 件</td>
            <td class="small">{{ v.members }}</td>
            <td class="nowrap"><button v-if="live(v)" class="small" @click="open(s, v)">メンバー</button><button v-else class="small" @click="undelete(s, v)">戻す</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="shown(s).v.isEmpty" class="empty">条件に合う金庫はありません。</p>
    <Modal v-for="v in s.editing.mapC(_.toList)" :key="v.id.toString" :onClose="_ => s.editing := None" :wide="true">
      <h2>金庫「{{ v.name }}」</h2>
      <VaultMembers :name="v.name" :members="s.members" :original="s.original" :canEdit="true" :admin="true" :onSaved="() => { s.editing := None; load(s) }" />
    </Modal>
  </div>
</template>

<style scoped>
.filter { margin-bottom: .6rem; flex-wrap: wrap; }
</style>
