package stoutouwai.core

import stoutouwai.shared.{GenerateReq, Rules, VaultRole}

import java.security.SecureRandom

/** シークレットの値を作る・まとめて書き出す、役割を決める（純粋なロジック）. */
object Secrets {
  private val rnd = new SecureRandom()

  private val Alnum = ('A' to 'Z') ++ ('a' to 'z') ++ ('0' to '9')
  private val Charsets: Map[String, IndexedSeq[Char]] = Map(
    "alnum" -> Alnum,
    "hex" -> ("0123456789abcdef": IndexedSeq[Char]),
    "base64url" -> (Alnum ++ "-_"),
    // シェル・URL・JSON で扱いにくい文字（引用符・バックスラッシュ・空白など）は入れない
    "symbols" -> (Alnum ++ "!#%+,-.:=@^_~")
  )

  /** 指定が正しければ、ランダムな値を作る. */
  def generate(g: GenerateReq): Option[String] =
    Charsets.get(g.charset).filter(_ => g.length >= 8 && g.length <= 1024).map { cs =>
      Iterator.continually(cs(rnd.nextInt(cs.size))).take(g.length).mkString
    }

  /** 本人の役割とグループの役割のうち、いちばん強いもの. システム管理者は admin. */
  def effectiveRole(roles: List[String], isAdmin: Boolean): Option[String] =
    if isAdmin then Some(VaultRole.Admin) else roles.filter(VaultRole.all.contains).maxByOption(VaultRole.rank)

  /** まとめて取り出すときの名前を決める. 環境変数の名前にできないもの・重なるものがあれば Left. */
  def envEntries(prefix: String, items: List[(String, String)]): Either[ErrorCode, List[(String, String)]] = {
    val named = items.map((p, v) => Rules.envKey(p, prefix) -> v)
    if !named.forall((k, _) => Rules.envName(k)) then Left(ErrorCode.EnvNameInvalid)
    else if named.map(_._1).distinct.size != named.size then Left(ErrorCode.EnvNameDuplicated)
    else Right(named.sortBy(_._1))
  }

  /** シングルクォートで囲む（中の ' は '\'' にする）. シェルでは、そのままの値として読める. */
  private def quote(v: String): String = "'" + v.replace("'", "'\\''") + "'"

  /**
   * dotenv の値. よく使われる dotenv の読み手（コンテナの起動の設定・各言語のライブラリ）がそのままの値として読める書き方を選ぶ.
   *  - ' を含まなければ、シングルクォート（中は何も解釈されない. 改行も 1 つの値になる）
   *  - ' を含み、" \ $ 改行を含まなければ、ダブルクォート（中に解釈される文字が無い）
   *  - どちらでもなければ、シェルと同じ '\'' の書き方（シェルの source では正しく読める. 読み手によっては崩れる）
   */
  private def dotenvValue(v: String): String =
    if !v.contains('\'') then s"'$v'"
    else if !v.exists(c => c == '"' || c == '\\' || c == '$' || c == '\n' || c == '\r') then s"\"$v\""
    else quote(v)

  /** dotenv（KEY='value'）. */
  def dotenv(entries: List[(String, String)]): String = entries.map((k, v) => s"$k=${dotenvValue(v)}\n").mkString

  /**
   * systemd の EnvironmentFile でそのまま読める形（KEY="value"）. ダブルクォートの中では \ " ` $ の前に \ を置く.
   * systemd は値の中の $ を展開しないが、\$ は $ として読むので、どの値もそのままの値になる（改行も 1 つの値になる）.
   */
  def systemd(entries: List[(String, String)]): String = entries.map { (k, v) =>
    val esc = v.flatMap(c => if c == '\\' || c == '"' || c == '`' || c == '$' then s"\\$c" else c.toString)
    s"$k=\"$esc\"\n"
  }.mkString

  /** シェルで eval できる形（export KEY='value'）. */
  def shell(entries: List[(String, String)]): String = entries.map((k, v) => s"export $k=${quote(v)}\n").mkString
}
