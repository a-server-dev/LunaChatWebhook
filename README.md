# LunaChatWebhook

Velocity 用のプラグインです。LunaChat（Velocity 版）の発言を、JSON にして HTTP で POST します。
あわせて、だれがどのサーバーにいるかの一覧を送ることと、Dynmap の Web チャットの発言を取りに行って全員に流すこともできます。
Dynmap 側は [EastDynmapBridge](https://github.com/a-server-dev/EastDynmapBridge) と組み合わせて使います。

## 必要なもの

- Velocity 3.5 以降
- LunaChat 3.0.20 以降（Velocity 版）
- Java 25

## ビルド

LunaChat 3.0.20 以降は Maven に無いので、サーバーに入れている `LunaChat.jar` を `libs/LunaChat.jar` に置いてからビルドします（git には入れません）。

```
./gradlew build
```

`build/libs/LunaChatWebhook-Velocity.jar` ができます。

## 設定（plugins/lunachatwebhook/config.properties）

| キー | 内容 |
|---|---|
| `url` | 発言の POST 先。カンマ区切りで複数書ける。既定は `http://127.0.0.1:8261/chat` |
| `players_url` | だれがどのサーバーにいるかの POST 先。空なら送らない |
| `webchat_url` | Dynmap の Web チャットの発言を取りに行く先。空なら取りに行かない |
| `token` | `Authorization: Bearer` に付ける値。空なら付けない |

EastDynmapBridge と組み合わせるときの例です。

```
url=http\://127.0.0.1\:8592/chat
players_url=http\://127.0.0.1\:8592/players
webchat_url=http\://127.0.0.1\:8592/webchat
```

## 送る JSON

### 発言（`url`）

LunaChat の `LunaChatVelocityChannelChatEvent` を、ほかのプラグインのあと（`PostOrder.LAST`）で受けて送ります。

```json
{"player":"east_company","uuid":"…","server":"lobby","channel":"g","personal":false,"global":true,
 "message":"NG ワードを伏せた本文","original":"もとの本文","cancelled":false,"time":1797761801078}
```

### プレイヤー一覧（`players_url`）

だれかが入る・移る・抜けると 1 秒後にまとめて送り、それとは別に 30 秒ごとにも送ります。Velocity が止まるときは、空の一覧を `shutdown: true` で送ります。

```json
{"players":[{"name":"east_company","uuid":"…","server":"minigames"}],"interval":30,"shutdown":false,"time":1797761801078}
```

### Web チャット（`webchat_url`）

2 秒ごとに空の JSON を POST し、返ってきた発言を、Velocity にいる全員に `[WEB] 名前: 本文` と流します（LunaChat は通しません）。

## 受信のテスト

`tools/receiver.py` は、届いた JSON を表示するだけのテスト用の受信サーバーです（`http://127.0.0.1:8261/chat`）。
