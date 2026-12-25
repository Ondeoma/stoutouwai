<script lang="scala">
import io.github.ondeoma.scalactive.components.routes.RouterComponent
import org.scalajs.dom
import stoutouwai.web.parts.*
import stoutouwai.web.views.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// 画面全体の枠: 上のヘッダー（金庫の一覧・メニュー）と、ルートごとの画面
case class State(ready: RV[Boolean] = RV(false), menu: RV[Boolean] = RV(false))

def initState() = State()

val routes: PathPatternRoutes = List(
  ("/", _ => VaultListView()),
  ("/login", _ => LoginView()),
  ("/v/:name", r => VaultView(name = r.pathname.groups("name"))),
  ("/v/:name/settings", r => VaultSettingsView(name = r.pathname.groups("name"))),
  ("/settings", _ => MySettingsView()),
  ("/admin", _ => AdminView()),
)

def mounted(s: State): Unit = {
  Fallback.install(routes)
  Api.clientConfig().foreach(c => Store.config := Some(c))
  if (dom.window.location.pathname.startsWith("/login")) s.ready := true
  else Api.me().onComplete {
    case Success(me) =>
      Store.me := Some(me)
      AppNames.set(me.appNames)
      s.ready := true
    case Failure(_) => ()
  }
}

def logout(): Unit = Api.logout().onComplete(r => dom.window.location.href = r.getOrElse("/"))

def userName = Store.me.mapC(_.map(_.name).getOrElse(""))
def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def showHeader = Store.me.mapC(_.isDefined)
/** 開発用のログイン（手元・プレビュー）では、固定の親鍵で動くことがあるので、本物の値を入れないよう知らせる. */
def devMode = Store.config.mapC(_.exists(_.devLogin))
</script>

<template>
  <div class="shell">
    <header v-if="showHeader" class="top">
      <RouterLink to="/" class="brand"><img :src='AppNames.logo("/logo.svg").v' alt="" height="28" class="brand-logo"><span>{{ AppNames.self }}</span></RouterLink>
      <RouterLink to="/" class="nav hide-sp">金庫</RouterLink>
      <span class="grow"></span>
      <AppSwitcher />
      <div class="me">
        <button class="ghost me-btn" @click="s.menu := !s.menu.v"><Avatar :user="meBrief.v" :size="26" /><span class="hide-sp">{{ userName }}</span> ▾</button>
        <div v-if="s.menu" class="menu-bg" @click="s.menu := false"></div>
        <div v-if="s.menu" class="menu" @click="s.menu := false">
          <RouterLink to="/settings">個人設定・APIキー</RouterLink>
          <RouterLink v-if="Store.isAdmin" to="/admin">管理</RouterLink>
          <AccountSwitcher />
          <a href="#" @click.prevent="logout()">ログアウト</a>
        </div>
      </div>
    </header>
    <div v-if="devMode" class="dev-banner" role="note">開発用・プレビューの環境です（だれでも名前だけでログインでき、親鍵も固定のことがあります）。本物のシークレットを入れないでください。</div>
    <main class="content">
      <RouterComponent v-if="s.ready" :routes="routes" :reloadOnQueryChange="false" />
    </main>
  </div>
  <DialogHost />
  <ToastHost />
</template>

<style scoped>
.shell { min-height: 100vh; min-height: 100dvh; display: flex; flex-direction: column; }
.content { flex: 1; min-width: 0; }
.top { height: var(--header); flex: none; display: flex; align-items: center; gap: .8rem; padding: 0 1rem; background: var(--bg);
  border-bottom: 1px solid var(--line); position: sticky; top: 0; z-index: 100; }
.me { position: relative; }
.menu { position: absolute; right: 0; top: 2.4rem; background: var(--bg); border: 1px solid var(--line); border-radius: 9px; box-shadow: var(--shadow);
  min-width: 230px; padding: .3rem; display: flex; flex-direction: column; z-index: 200; }
.menu-bg { position: fixed; inset: 0; z-index: 199; }
.dev-banner { background: var(--warn); color: var(--on-accent); padding: .35rem 1rem; font-size: .85rem; text-align: center; }
@media (max-width: 720px) { .top { padding: 0 .6rem; gap: .4rem; } }
</style>
