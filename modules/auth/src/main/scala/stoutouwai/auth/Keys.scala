package stoutouwai.auth

/** 金庫のアクセストークン（stoutouwai_vt_ で始まる. サーバー・CI 用）. */
object VaultTokens extends sbirds.auth.ApiKeys("stoutouwai_vt_")

/** 人の APIキー（stoutouwai_ で始まる）. アクセストークンと見分けられるよう、stoutouwai_vt_ で始まるものは作らない. */
object ApiKeys extends sbirds.auth.ApiKeys("stoutouwai_") {
  override def generate(): (String, String) =
    Iterator.continually(super.generate()).find((k, _) => !VaultTokens.looksLike(k)).get

  override def looksLike(s: String): Boolean = super.looksLike(s) && !VaultTokens.looksLike(s)
}
