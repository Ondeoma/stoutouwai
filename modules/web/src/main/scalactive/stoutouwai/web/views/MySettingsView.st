<script lang="scala">
import stoutouwai.web.*
import stoutouwai.web.parts.*

// 個人設定: プロフィール・画面の色・APIキー
case class State()

def initState() = State()

def mounted(s: State): Unit = pageTitle("個人設定")

def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def myName = Store.me.mapC(_.map(_.name).getOrElse(""))
def myEmail = Store.me.mapC(_.flatMap(_.email).getOrElse(""))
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
      <TimeSettings />
    </section>

    <section class="panel">
      <h2>APIキー（REST API）</h2>
      <p class="muted small">プログラムから、あなたの代わりに {{ AppNames.self }} の REST API を使うためのキーです。<code>Authorization: Bearer &lt;キー&gt;</code> で送ります。
        権限は「あなたの金庫の役割」と「キーのスコープ」の両方を満たす範囲です。</p>
      <p class="small"><b>サーバーや CI には、APIキーではなく、金庫の設定で発行する「アクセストークン」を使ってください</b>（金庫とパスの範囲を絞れ、人が抜けても困りません）。複数の金庫をまとめて扱う配置の作業などには、システム管理者に「サービスアカウント」を作ってもらってください。</p>
      <ApiKeys base="/api/me/api-keys" owner="あなた" :noExpiry="false" note="個人のキーは 1 年までです。最後にログインしてから 30 日を過ぎると、ログインし直すまで使えなくなります。" :scopes="KeyScopes.all" :samples="KeyScopes.samples" />
    </section>
  </div>
</template>

<style scoped>
.avatar-row { margin-bottom: .8rem; gap: 1rem; }
</style>
