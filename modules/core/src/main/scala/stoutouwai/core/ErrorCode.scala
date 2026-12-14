package stoutouwai.core

/**
 * stoutouwai のエラーコード（すべてのエラーをここにまとめる）.
 * 1xxx: 認証・APIキー・共通（要求の形・回数の制限）, 2xxx: 金庫・メンバー, 3xxx: シークレット,
 * 4xxx: アクセストークン, 5xxx: ユーザーの管理, 9xxx: サーバー内部・バックグラウンドの処理.
 */
enum ErrorCode(val code: String, val status: Int, val message: String) extends sbirds.shared.ErrorCode {
  case OidcNotConfigured extends ErrorCode("STOUTOUWAI-1002", 503, "OIDC が設定されていません")
  case LoginExpired extends ErrorCode("STOUTOUWAI-1003", 400, "ログインの有効期限が切れました。もう一度ログインしてください")
  case LoginFailed extends ErrorCode("STOUTOUWAI-1004", 401, "ログインできませんでした。もう一度ログインしてください")
  case UserDisabled extends ErrorCode("STOUTOUWAI-1005", 403, "このユーザーは無効にされています")
  case LoginCodeStateRequired extends ErrorCode("STOUTOUWAI-1006", 400, "code と state が必要です")
  case NameRequired extends ErrorCode("STOUTOUWAI-1007", 400, "名前を入力してください")
  case NameTooLong extends ErrorCode("STOUTOUWAI-1008", 400, "名前は100文字までにしてください")
  case ApiKeyExpiryTooLong extends ErrorCode("STOUTOUWAI-1009", 400, "有効期限は3650日までにしてください")
  case ApiKeyScopeInvalid extends ErrorCode("STOUTOUWAI-1010", 400, "スコープは read / write / admin から選んでください")
  case ApiKeyNotFound extends ErrorCode("STOUTOUWAI-1012", 404, "APIキーが見つかりません")
  case NotLoggedIn extends ErrorCode("STOUTOUWAI-1014", 401, "ログインしてください")
  case ApiKeyNeedsWrite extends ErrorCode("STOUTOUWAI-1015", 403, "このAPIキーは参照専用です（write スコープが必要です）")
  case AdminOnly extends ErrorCode("STOUTOUWAI-1016", 403, "管理者だけが使えます")
  case SessionOnly extends ErrorCode("STOUTOUWAI-1017", 403, "この操作は画面からのみ行えます")
  case RequestBodyInvalid extends ErrorCode("STOUTOUWAI-1018", 400, "リクエストの内容が正しくありません")
  case TooManyRequests extends ErrorCode("STOUTOUWAI-1019", 429, "短い時間に要求が多すぎます。しばらく待ってからもう一度試してください")
  case CrossSiteRequest extends ErrorCode("STOUTOUWAI-1020", 403, "別のサイトからの要求は受け付けません")
  case BodyTooLarge extends ErrorCode("STOUTOUWAI-1021", 413, "本文が大きすぎます")
  case PageNotFound extends ErrorCode("STOUTOUWAI-1023", 404, "ページが見つかりません")
  case TokenNotAllowed extends ErrorCode("STOUTOUWAI-1024", 403, "アクセストークンでは使えない操作です")
  case PersonalKeyExpiryTooLong extends ErrorCode("STOUTOUWAI-1025", 400, "個人の APIキーの有効期限は365日までにしてください")
  // 画面はこのコード（stoutouwai.shared.Reauth.Code）を受けて、IdP で再認証させる
  case ReauthRequired extends ErrorCode(stoutouwai.shared.Reauth.Code, 403, "値を見るには、もう一度ログインして本人であることを確かめてください")
  case VaultNotFound extends ErrorCode("STOUTOUWAI-2001", 404, "金庫が見つかりません")
  case VaultNameInvalid extends ErrorCode("STOUTOUWAI-2002", 400, "金庫の名前は、英小文字・数字・ハイフンで63文字までにしてください（先頭は英小文字か数字）")
  case VaultNameTaken extends ErrorCode("STOUTOUWAI-2003", 409, "同じ名前の金庫があります")
  case VaultForbidden extends ErrorCode("STOUTOUWAI-2004", 403, "この金庫でその操作をする権限がありません")
  case VaultDeleteConfirm extends ErrorCode("STOUTOUWAI-2005", 400, "確認のため、confirm に金庫の名前を指定してください")
  case DescriptionTooLong extends ErrorCode("STOUTOUWAI-2006", 400, "説明は1000文字までにしてください")
  case MemberInvalid
    extends ErrorCode("STOUTOUWAI-2007", 400, "メンバーは、ユーザーかグループのどちらか一方と、役割（read / write / admin）で指定してください")
  case MemberNeedsAdmin extends ErrorCode("STOUTOUWAI-2008", 400, "管理の役割のユーザーを1人以上残してください")
  case MemberTooMany extends ErrorCode("STOUTOUWAI-2009", 400, "メンバーは200件までです")
  case MemberUserNotFound extends ErrorCode("STOUTOUWAI-2010", 400, "メンバーに指定したユーザーが見つかりません")
  case VaultTooMany extends ErrorCode("STOUTOUWAI-2011", 400, "1人が作れる金庫は100個までです")
  case VaultRestoreNameTaken
    extends ErrorCode("STOUTOUWAI-2012", 409, "同じ名前の金庫があるため戻せません（今ある金庫を消してから戻してください）")
  case SecretNotFound extends ErrorCode("STOUTOUWAI-3001", 404, "シークレットが見つかりません")
  case SecretPathInvalid extends ErrorCode("STOUTOUWAI-3002", 400, "パスは、英数字と _ . - の区切りを / でつないで200文字までにしてください")
  case SecretValueTooLarge extends ErrorCode("STOUTOUWAI-3003", 400, "値は64KiBまでにしてください")
  case SecretValueBoth extends ErrorCode("STOUTOUWAI-3004", 400, "value と generate は、どちらか一方だけを指定してください")
  case GenerateInvalid extends ErrorCode(
      "STOUTOUWAI-3005",
      400,
      "generate の length は8〜1024、charset は alnum / hex / base64url / symbols にしてください"
    )
  case VersionNotFound extends ErrorCode("STOUTOUWAI-3006", 404, "その版は見つかりません")
  case PrefixInvalid extends ErrorCode("STOUTOUWAI-3007", 400, "prefix は空か、/ で終わるパスにしてください")
  case EnvFormatInvalid extends ErrorCode("STOUTOUWAI-3008", 400, "format は dotenv / systemd / shell / json のどれかです")
  case EnvNameInvalid extends ErrorCode("STOUTOUWAI-3009", 400, "環境変数の名前にできないパスがあります")
  case EnvNameDuplicated extends ErrorCode("STOUTOUWAI-3010", 400, "環境変数の名前が重なるパスがあります")
  case SecretDecryptFailed extends ErrorCode("STOUTOUWAI-3011", 500, "値を復号できませんでした（親鍵の設定を確かめてください）")
  case SecretValueRequired extends ErrorCode("STOUTOUWAI-3012", 400, "新しいシークレットには value か generate を指定してください")
  case SecretTooMany extends ErrorCode("STOUTOUWAI-3013", 400, "シークレットは1つの金庫に1000件までです")
  case VersionIsCurrent extends ErrorCode("STOUTOUWAI-3014", 400, "今の版は消せません（値を変えてから消すか、シークレットごと消してください）")
  case SecretRestorePathTaken
    extends ErrorCode("STOUTOUWAI-3015", 409, "同じパスのシークレットがあるため戻せません（今あるシークレットを消してから戻してください）")
  case TokenNotFound extends ErrorCode("STOUTOUWAI-4001", 404, "アクセストークンが見つかりません")
  case TokenPathDenied extends ErrorCode("STOUTOUWAI-4002", 403, "このアクセストークンでは、このパスを扱えません")
  case TokenTooMany extends ErrorCode("STOUTOUWAI-4003", 400, "アクセストークンは1つの金庫に100件までです")
  case UserSelfDemotion extends ErrorCode("STOUTOUWAI-5001", 400, "自分自身を無効にしたり、管理者権限を外したりはできません")
  case UserNotFound extends ErrorCode("STOUTOUWAI-5002", 404, "ユーザーが見つかりません")
  case ServiceAccountOnly extends ErrorCode("STOUTOUWAI-5003", 400, "管理の画面からは、サービスアカウントにだけ APIキーを発行できます")
  case Unexpected extends ErrorCode("STOUTOUWAI-9001", 500, "サーバーでエラーが発生しました")
  case PurgeFailed extends ErrorCode("STOUTOUWAI-9002", 500, "古いデータの掃除に失敗しました")
  case HealthCheckFailed extends ErrorCode("STOUTOUWAI-9007", 503, "ヘルスチェックで DB に接続できませんでした")
  case RewrapFailed extends ErrorCode("STOUTOUWAI-9010", 500, "金庫の鍵を新しい親鍵で暗号化し直せませんでした")
  case DekRotateFailed extends ErrorCode("STOUTOUWAI-9011", 500, "金庫の鍵を作り直せませんでした（親鍵の設定を確かめてください）")
}
