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
