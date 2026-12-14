package stoutouwai.shared

// sbirds-lib の共有の型
export sbirds.shared.{ErrorDto, Timestamp}

/** 値の表示の前の再認証（サーバーの ErrorCode.ReauthRequired と画面で同じコードを使う）. */
object Reauth {
  val Code = "STOUTOUWAI-1026"
}
