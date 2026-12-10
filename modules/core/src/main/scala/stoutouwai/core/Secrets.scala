package stoutouwai.core

import stoutouwai.shared.{GenerateReq, Rules}

import java.security.SecureRandom

/** シークレットの値を作る・まとめて書き出す（純粋なロジック）. */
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

  /** まとめて取り出すときの名前を決める. 環境変数の名前にできないもの・重なるものがあれば Left. */
  def envEntries(prefix: String, items: List[(String, String)]): Either[ErrorCode, List[(String, String)]] = {
    val named = items.map((p, v) => Rules.envKey(p, prefix) -> v)
    if !named.forall((k, _) => Rules.envName(k)) then Left(ErrorCode.EnvNameInvalid)
    else if named.map(_._1).distinct.size != named.size then Left(ErrorCode.EnvNameDuplicated)
    else Right(named.sortBy(_._1))
  }

  /**
   * シングルクォートで囲む（中の ' は '\'' にする）. シェルの source・eval では、どの値もそのままの値として読める
   * （シングルクォートの中では ` $ \ " 改行も何も解釈されない. 改行を含む値も 1 つの値になる）.
   */
  private def quote(v: String): String = "'" + v.replace("'", "'\\''") + "'"

  /**
   * dotenv（KEY='value'）. `source .env`・`set -a; . .env` で読まれることがあるので、シェルで安全な書き方（シングルクォート）だけを使う.
   * ' を含む値は '\'' の書き方になる（シェルでは正しく読める. シェルでない dotenv の読み手によっては崩れる）.
   */
  def dotenv(entries: List[(String, String)]): String = entries.map((k, v) => s"$k=${quote(v)}\n").mkString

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

/** まとめて取り出すときの形式. json なら応答は application/json、ほかは text/plain. */
enum EnvFormat(val name: String, val json: Boolean) {
  case Dotenv extends EnvFormat("dotenv", false)
  case Systemd extends EnvFormat("systemd", false)
  case Shell extends EnvFormat("shell", false)
  case Json extends EnvFormat("json", true)

  def render(entries: List[(String, String)]): String = this match {
    case Dotenv => Secrets.dotenv(entries)
    case Systemd => Secrets.systemd(entries)
    case Shell => Secrets.shell(entries)
    case Json =>
      io.circe.Json.obj(entries.map((k, v) => k -> io.circe.Json.fromString(v))*).noSpaces
  }
}

object EnvFormat {
  def parse(s: String): Option[EnvFormat] = values.find(_.name == s)
}
