# 變更紀錄

本檔案記錄此專案所有值得注意的變更。

## 1.0.1（未發布）

### 修正

- Unlink 已達成資格的 Invitation 後，Inviter 再次達到同一個 Milestone Reward 門檻時，資格判定不再失敗；已交付過的門檻直接略過，不會重複發放，也不會卡住該玩家其他的待補發獎勵。
- 玩家仍有 `CLAIMED` 的 Invitation 時，Eligibility Reset 改為拒絕並要求先 Unlink，避免同一位 Invitee 同時有兩名 Inviter 並重複領獎。
- 外部插件透過 API 要求重新評估資格時，每個待補發的 Reward Action 改用它自己所屬 Invitation 的 Inviter 與 Invitee，不再套用錯誤的名稱。
- 以 `admin storage migrate` 離開維護模式時，會先把當機前中斷的 Reward Action 標記為 `UNCERTAIN`，讓管理員可以處理，不再卡在 `PROCESSING`。
- 代入 `CONSOLE_COMMAND` 與 `PLAYER_COMMAND` 的玩家名稱只接受英數字、`_`、`.` 與 `-`。名稱含 `@`、空白或其他字元時，該 Action 在送出前進入 `FAILED`，避免被當成目標選擇器或額外參數。

### 文件

- 規格改為與程式行為一致：玩家第一次建立自己的 Invite Code 時即成為 Inviter，之後不能再 Claim；Eligibility Reset 不會撤銷已建立的 Invite Code。

## 1.0.0（2026-11-10）

正式發布的附件、產物來源與驗收範圍見 [v1.0.0 Release](https://github.com/Command1264/InviteCodeKt/releases/tag/v1.0.0) 與 [1.0.0 發版紀錄](docs/releases/1.0.0.md)。

- 玩家 status 顯示目前登記批次的邀請關係。
- 健康檢查顯示 Git 提交前七碼與 UTC 打包時間。

### 新增

- status 只顯示主要拒絕原因；邀請碼輸入標籤不綁定位數，同類錯誤與重試指引統一成單句紅色。
- 修正輸入 Dialog 在到期邊界或排程提早觸發時未關閉，以及逾時提交無回覆；仍保留設定的輸入期限。

- 健康檢查的狀態與整合能力依設定語系顯示，並以語意顏色區分狀態、布林值與獎勵數量。

- Console 多行回覆逐行保留核心 log 標頭，一般回覆每行 prefix；help 合併入口、使用後台標題與文字導航。doctor／inspect／離線診斷與雙語分號句拆行，玩家報告保留一次標題 prefix。

- help 依標題估算寬度補長框線；返回依權限篩選後的上層分頁定位，避免第 2 頁項目返回第 1 頁。

- 首頁 `/ic help` 點擊直接開啟說明，與管理員說明入口一致；其他操作維持只填入聊天列。

- help 使用同列 prefix／標題分隔線與固定三項導航；可用項目黃色且可點擊，停用項目深灰且沒有互動事件，Console 同步呈現狀態。

- 統一指令、help、status／stats、聊天確認、原生 Dialog 與 MESSAGE 資格通知的 prefix、樣式及 HEX 解析；Console 使用可讀 16 色且不額外套裝飾，動態值不會被重新當成格式。
- 套用完整繁中／英文文案；help 改為五項常用首頁、權限篩選的分類／分頁與完整用法詳情；唯讀導覽可點擊，操作只填入指令，所有 help 路徑及適用參數支援權限分級 Tab；確認畫面的 prefix 獨立一行，保留邀請碼複製、綠紅按鈕與 hover。已有自訂語系不被覆寫。
- messages 缺鍵可使用 JAR 內建語系備援；設定載入前補回缺少的內建 YAML，不覆寫既有設定，寫入中斷不留下半份目標檔案。
- 初始 Kotlin 多模組專案骨架。
- 標準領域詞彙與已接受的 1.0 設計規格。
- Java 8 bytecode 驗證與初始 CI workflow。
- 最小 Bukkit 插件 metadata 與設定範例。
- SQLite persistence adapter、明確 schema migration、原子 Claim／Reward Delivery、可稽核且具復原流程的 Reward 狀態歷史，以及跨重啟 repository contract tests。
- Claim 防濫用使用獨立 HMAC-SHA-256 密鑰與 30 天到期網路雜湊，支援 `ALLOW`／`WARN`／`DENY`，不保存或記錄原始 IP 與雜湊。
- 可設定的 Qualification Policy、內建與外部 condition provider、短路求值、不可逆 qualification，以及 Qualification Fact 的 SQLite transaction。
- Qualification 與 Inviter milestone 獎勵規劃、穩定冪等鍵、先保存後執行的 Reward Action 狀態流程、離線補發邊界、失敗復原與 Vault Economy adapter。
- Bukkit runtime 狀態、版本化 YAML 與語系 snapshot、明確 SQLite migration／maintenance mode，以及不阻塞 server main thread 的單一背景 executor。
- 全新 SQLite 安裝會在首次啟動自動建立 schema 與防濫用密鑰；既有資料庫升級仍使用明確 migration。
- 玩家 Invite Code、Claim Confirmation、私密聊天輸入、status／stats、登入日 Qualification 與 Pending Reward 補發流程。
- 可稽核的 Invitation、Eligibility、Reward、Code Rotation 與 Storage 管理指令，以及唯讀 doctor 與原子 reload。
