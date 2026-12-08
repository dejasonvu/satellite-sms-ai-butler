# 衛星簡訊 AI 管家

用兩台 Android 模擬器展示受限通訊下的急件轉發、定時摘要、短回覆及斷線補送。專題使用合成訊息。App 支援規則模式和模型輸出重播，內附的 `synthetic-demo-mock` 供練習與展示。

## 建置與安裝

使用 Android Studio、JDK 17、Android SDK 35 和 SDK Platform-Tools。專案固定 Gradle 8.11.1、AGP 8.9.2 和 Kotlin 2.1.21。啟動兩台支援 SMS 模擬的 API 35 手機 AVD。

在專案根目錄執行下列指令。先用 `adb devices` 核對 Gateway 為 `emulator-5556`、Client 為 `emulator-5554`。

```sh
./gradlew :app:assembleGatewayDebug :app:assembleClientDebug :core:test
adb devices
adb -s emulator-5556 install -r app/build/outputs/apk/gateway/debug/app-gateway-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/client/debug/app-client-debug.apk
```

## 配對與本機簡訊中心

打開兩端 App，授予簡訊權限，填入下列模擬器測試號碼。兩端使用同一組 64 字元十六進位測試密鑰。改用不同密鑰時，App 會建立新的配對狀態。

| App | ADB 裝置 | SMS 目的號碼 | 允許的來源號碼 |
| --- | --- | --- | --- |
| Client | `emulator-5554` | `5556` | `15555215556` |
| Gateway | `emulator-5556` | `5554` | `15555215554` |

展示可使用本機簡訊中心。Gateway 和 Client 透過 Android `SmsManager` 提交簡訊。本機簡訊中心將 debug 版已提交的封包送進對端的虛擬數據機，再由 Android 重組並交給對端 App。

配對後，用 Python 3.9 以上執行：

```sh
python3 tools/avd_sms_relay.py
```

看到 `Local SMS relay ready` 後再載入展示資料，按 Ctrl+C 結束。轉接程式像簡訊中心一樣存了再轉送：

- 模擬器 console 回 OK 才算送達；失敗就留在佇列，以 1、2、4……30 秒的間隔重試，同一支手機的後續封包會等前一則送達。
- 讀不到某支手機（檔案寫到一半、ADB 逾時、配對不符）只暫停那個方向，另一個方向照常運作。
- 送達紀錄存在 `build/avd_sms_relay_state.json`，重開轉接程式不會漏送停機期間提交的封包，也不會重送。第一次啟動會略過啟動前已提交的封包；要重新開始可加 `--fresh`。
- 測試：`python3 -m unittest discover -s tools -p 'test_*.py'`。

在這台 Mac 的模擬器（37.3.10、Android 37 映像）上，兩台模擬器直接互傳的簡訊雙向都送不到（送出端回報成功、接收端收件匣是空的），所以展示一律使用本機簡訊中心。

## AI 轉接程式與錄製（Gemini）

金鑰只放在 repo 根目錄的 `.env`（已被 `.gitignore` 排除，不進 APK、Git 或繳交的 zip）。在自己的終端機執行，金鑰不會出現在畫面或指令紀錄：

```sh
read -s "k?貼上 Gemini 金鑰後按 Enter: " && printf 'LLM_API_KEY=%s\n' "$k" > .env && chmod 600 .env && unset k
```

預設模型 `gemini-3.5-flash-lite`、thinking level `minimal`；可在 `.env` 用 `LLM_MODEL`、`LLM_THINKING` 覆寫。免費方案送出的內容可能被 Google 用來改進產品，所以只送合成訊息。

```sh
python3 tools/model_proxy.py --check   # 只送一則固定的合成訊息，確認金鑰與格式
python3 tools/model_proxy.py           # 啟動轉接程式（127.0.0.1:8787；模擬器內是 10.0.2.2:8787）
```

轉接程式開著時，在另一個終端機錄製一個情境（每則事件只呼叫一次；預設每 4.5 秒一則，避開免費方案的每分鐘上限）：

```sh
./gradlew -q -PcoreOnly :core:recordReplay --args='fixtures/demo.json fixtures/replay/demo-gemini.json'
./gradlew -q -PcoreOnly :core:run --args='fixtures/demo.json build/exp-demo fixtures/replay/demo-gemini.json'
```

錄製只送硬規則沒處理、規則判為摘要的事件；警報、廣告、驗證碼不會送出。輸出檔已存在時會拒絕覆寫；改了 prompt 或模型就刪掉重錄。`LLM_PROVIDER=mock` 會回固定答案、不連網，用來測流程。

測試（不需金鑰、不連網）：`python3 -m unittest discover -s tools -p 'test_*.py'`、`./gradlew -q -PcoreOnly :core:test`。

## 展示與驗收

1. 在 Gateway 選規則模式或開啟重播，按「載入展示」。內建的重播會顯示 `synthetic-demo-mock`。
2. Client 收到急件後，按「收到」或送短句。確認 Gateway 的模擬送件匣在原對話顯示回覆。
3. 在 Gateway 按「發送摘要」，確認 Client 收到一段 D。自動摘要時段為台北時間 09:00 與 18:00，Gateway 需保持在前景。
4. 在 Gateway 按「模擬斷線」及「載入補送案例」。等訊息進入待送清單後，在 Client 按「恢復連線」。確認 Gateway 收到 H 並補送急件，而且同一警報只送出最新版本。
5. 依 `SPEC.md` §9 完成 V1–V6。以 Client 收件匣和 Gateway 模擬送件匣的內容確認送達。

## 離線實驗

```sh
./gradlew -PcoreOnly :core:test
./gradlew -PcoreOnly :core:run \
  --args='fixtures/demo.json core/build/demo-results fixtures/replay/demo-mock.json'
./gradlew -PcoreOnly :core:run \
  --args='fixtures/recovery.json core/build/recovery-results'
```

產出 `metrics.csv`、`sms.csv`、`facts.csv`、`decisions.csv`。帶斷線區間的情境會多跑 FIFO 與合併兩組。第三參數為重播 JSON，省略或填 `-` 時 AI 組退回規則。第四參數可指定每段秒數（預設 30）。`facts.csv` 的比對是原文片語檢查，正式成績依收訊本文、時間和人工評分確認。三個隨附情境是練習資料。

## 模型 API 接入

目前使用 `ModelDecider` 契約與 `ReplayDecider`。每筆一般事件最多有一筆決策，重播時間會套用相同的 5 秒逾時規則。依 `SPEC.md` §3 接上模型轉接程式後，以合成訊息錄製。匯出時填 `scenarioId`、`modelId`、`promptVersion` 及按事件 ID 索引的 `decisions`。在 Gateway 按「匯入重播檔」再匯入對應情境。決策格式見 `fixtures/replay/demo-mock.json`。API 金鑰只放轉接程式環境。正式報告使用實際模型的錄製資料。
