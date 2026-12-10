---
date: 2026-12-11
topic: エージェントの利用枠（クォータ）表示（PR-G）
---

## 依頼

「スマホアプリでもClaude CodeとかAntigravityのクォータ表示できるといいな。デスクトップアプリの左下に出るポップアップみたいな」。

## 調べて決めたこと

- デスクトップのポップアップと同じ値は `orca account list --json` の `result.rateLimits`（rendererの `rateLimits.getState` と同じ状態）。ペアリング接続のRPCには利用枠用のメソッドが無いので、読み取り専用のCLI1本で足りる。Orca本体が約10秒ごとに更新する。各社の枠は再計算しない。
- 返すのは status が ok の提供元だけ（Claude Code・Codex・Antigravity を先頭に）。使っていないアカウント、メール、アカウントID、認証の出どころは返さない。
- Antigravity の窓名は「Limit Remaining」だが、デスクトップ（provider-usage-panel）は `usedPercent` を使用率として扱い、窓名は長さ（週・5時間）に置き換えて表示している。同じ意味で使用率として返す。使用/残りは設定 `ui.usagePercentageDisplay`（orca-data.json）に従い、読めなければ used。色は使用率 80%以上で黄、90%以上で赤。
- 画面はメインBot画面の右上（Bot一覧ボタンの隣）のボタンから開く下からのシート。説明文なし。取得に失敗した間は最後の値を保ち、値が無ければ「—」だけ。開いている間は10秒ごとに更新。
- 確認: サーバーはfixtureのテスト＋実Orcaに向けた一時サーバーでCLIの値と一致。アプリはエミュレーター（320dp）＋mock。`docs/images/2026-12-11-quota-sheet.png`。

## 話の流れ

- コーディネーターから、コードを書く前に「CLIかペアリングRPCで読めるか」を調べて報告し、返事を待つ指示。
- 調査の結果、CLI `orca account list --json` の `rateLimits` で足りると報告し、`GET /api/quota` 1本＋右上のシートを提案。表示対象は「ok な全提供元で作る（Cursor・z.ai も含むか確認）」とした。
- コーディネーターは方針を承認。補足4点: ok の全提供元を Claude Code・Codex・Antigravity 先頭で／使っていないアカウントは出さない／メール等は返さない／Antigravity の「Remaining」窓名は renderer の扱いに合わせる／失敗時は説明文なしで印だけ。
- サーバー側を先に実装し、PR #44 のマージ通知後に main を取り込んでアプリ側を実装。PR #45 を作成して完了報告。

## 却下したこと

- ペアリングRPCで取る案: 利用枠用のメソッドが無く（`github.rateLimit` のみ）、CLI で足りるため。
- 各社の枠を自前で再計算する案: Orca本体の値が正で、依頼の制約でもあるため。
- メール・アカウントID・認証の出どころを返す案: 表示に不要で、秘密に近いため。
- 取得失敗時に説明文を出す案: 説明文なしの方針。最後の値を保つか「—」だけにした。

## 未解決 / 次にやること

- デスクトップのポップアップ画面そのものとの目視照合と実機確認は未実施。実機では右上アイコンの位置、シートの10秒更新、Orca停止時に「—」だけになることを見る。
- PR #45 のマージ・反映・配信は本人。

## 独立レビュー（PR #45、別セッションの reviewer）

- コーディネーターから、コードを変えずに PR #45 を読む・テスト・読み取り専用の `orca` CLI 実行だけで見る依頼（Claude Opus 5.5 xhigh）。
- 確認できたこと: サーバー 162件・Android 212件（`--rerun-tasks`）すべて合格。実Orcaに向けた一時サーバーで `GET /api/quota` が200、メール・ID・authProvenance の漏れなし、1回1.5〜3.5秒。デスクトップの provider-usage-panel のバンドルと突き合わせ、使用/残り・色・Antigravity の「Remaining」（Orca本体側で 1-remaining_fraction に変換済み）・Fable・Codex の5時間枠なし・buckets 重複除去・resetsAt は同じ意味。
- 判定は request_changes（必須1件）。`QuotaSheet.kt:71-80` の10秒更新にライフサイクル条件がなく、シートを開いたまま裏に回すと `/api/quota` と `orca account list` が10秒ごとに続く。既存画面と同じ `repeatOnLifecycle(STARTED)` で包めば直る。
- 推奨1件: `quota.ts:59` が status error を捨てるため、Orca が前回の値を保持している間（通常30分、レート制限時は24時間）、デスクトップに出ている提供元がスマホから消える。小4件（例: Z.ai の monthly はデスクトップでは MCP 枠なのに「月」と出る）。
- アプリの動作確認は、エミュレーターが他の作業者と共用の可能性があるため APK を入れ替えず、コード読みと既存スクショで判断した。

## 独立レビュー（2人とも request_changes）を受けた直し

- 使用/残りの設定: 現行Orcaは設定を `profile-state.db`（SQLite）に書き、旧 `orca-data.json` は更新されない。`.authority` が `sqlite` のときは読み取り専用の `/usr/bin/sqlite3`（2秒で打ち切り、launchdのPATHでも使える）で ui 行を読み、それ以外は旧JSON、読めなければ used。全体も2.5秒で used に落とし、固まった読み取りに応答を巻き込ませない。置き場所は Application Support/orca 配下で、サーバーが既に読んでいる場所。orca CLI には設定を出すコマンドが無かった。
- シートの10秒更新を `repeatOnLifecycle(STARTED)` で包み、裏に回ると止める。残り時間は取得のたびに現在時刻を進め、同じ応答でも動く。
- `status: error` でも Orca が前回の値を持つ間はデスクトップ同様に出す（Codex のサインインし直しだけ除く）。長さ不明（0分）のバケットは windowName（Limit Remaining を除く）で残す。Z.ai の月間は MCP、Cursor の全体枠は Plan、グループの無い枠はその名前。
- 開いたシートが画面の切り替わり（読み込み中→会話）で閉じないよう、シートは MainScreen で1つ持つ。残りの設定のときは「残り」を添えて方向を分かるようにした。
