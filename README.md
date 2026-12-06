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

看到 `Local SMS relay ready` 後再載入展示資料。轉接程式只轉送啟動後提交的封包，按 Ctrl+C 結束。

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
