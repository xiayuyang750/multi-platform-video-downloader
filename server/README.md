# 授权服务（Cloudflare Worker）

一机一码的后端，只做一件事：记录「哪个密钥绑在哪台设备上」。
代码是单文件 [`worker.js`](./worker.js)，不需要数据库服务器 —— 数据放在 Cloudflare KV 里。

---

## 一、它是怎么工作的

```
用户输入 WM-XXXX-XXXX-XXXX
        │
        ▼
App 算出本机设备码（ANDROID_ID + 厂商/型号 的 SHA-256 前 32 位）
        │
        ▼
POST /api/activate { key, device }
        │
        ├── 密钥不存在        → 提示「密钥不存在」
        ├── 已被停用          → 提示「已被停用」
        ├── 已绑在别的设备    → 提示「已绑定另一台设备」
        └── 没绑过 / 就是本机 → 绑定并签发 30 天有效的 token
        │
        ▼
App 保存 token；之后每次启动静默调 /api/verify 续期
```

- **换手机**：设备码不同 → 服务端拒绝，必须由你在管理页解绑。
- **离线**：token 还在有效期内就照常使用，联网后自动续期。
- **清应用数据**：本地 token 没了，但设备码没变，重新输入同一个密钥即可恢复。

---

## 二、部署到 Cloudflare（网页操作，不用装命令行）

### 1. 注册

打开 <https://dash.cloudflare.com/sign-up> 注册一个免费账号，登录后进入控制台。

### 2. 创建 Worker

左侧 **Workers & Pages** → **Create** → **Worker** → 名字填 `watermark-license` → **Deploy**。

部署后会进入在线编辑器：把仓库里 [`worker.js`](./worker.js) 的**全部内容**粘贴进去，覆盖默认代码，点右上角 **Deploy**。

### 3. 创建 KV 命名空间

左侧 **Storage & Databases** → **KV** → **Create namespace** → 名字填 `LICENSES`。

### 4. 绑定 KV

回到 Worker → **Settings** → **Bindings** → **Add** → **KV namespace**：

- Variable name：`LICENSES`（必须一字不差）
- KV namespace：选刚才创建的 `LICENSES`

### 5. 配置三个密文变量

同一个 **Settings** 页 → **Variables and Secrets** → **Add**：

| 名称 | 类型 | 值 |
|---|---|---|
| `LICENSE_PRIVATE_KEY` | Secret | ECDSA P-256 私钥（PKCS#8 PEM，即 `server/license_private_key.pem` 完整内容；v2 token 签发用，**勿入仓库/勿发给任何客户端**） |
| `LICENSE_SECRET` | Secret | 旧版 HMAC 校验密钥，沿用原值（仅用于兼容旧版客户端/旧凭证） |
| `ADMIN_TOKEN` | Secret | 你自己定的管理口令，登录管理页要用 |

`LICENSE_SECRET` 一旦换掉，旧版 HMAC 凭证会立即失效（v2 凭证由 `LICENSE_PRIVATE_KEY` 签发，不受影响）。

若缺少 `LICENSE_PRIVATE_KEY`，激活与校验会直接返回 500「服务器出错：服务器未配置 LICENSE_PRIVATE_KEY」——到「Variables and Secrets」补配 Secret 并部署即可，不需要改代码。

### 6. 记下地址

Worker 的地址形如：

```
https://watermark-license.你的子域.workers.dev
```

打开 `https://.../admin`，输入 `ADMIN_TOKEN`，就能生成密钥、搜索/筛选、看绑定情况与设备信息、停用、解绑、删除、导出 CSV。

### 7. 让 App 指到这个地址

`android/app/build.gradle.kts` 已默认内置正式地址 `https://watermark-license.xiayuyang750.workers.dev`，直接打包即可用。换自定义域名或本地联调时再覆盖：

```powershell
& 'D:\Dev-env\Gradle97\Program\bin\gradle.bat' -p android assembleRelease --offline `
  "-PlicenseBaseUrl=https://watermark-license.你的子域.workers.dev"
```

构建时若地址仍含 `not-configured` 会直接报错拦截，避免再打出新装无法激活的包。

---

## 三、重要：国内访问问题

`*.workers.dev` 在国内**经常连不上**，这不是代码问题，是域名本身被干扰。

正式对外发布前，建议：

1. 买一个自己的域名（几十元/年），托管到 Cloudflare；
2. 在 Worker → **Settings** → **Domains & Routes** → **Add custom domain**，绑定 `license.你的域名`；
3. 打包时把 `licenseBaseUrl` 换成这个自定义域名。

在没绑定自定义域名之前，这套只适合自己测试。

---

## 四、本地联调（不部署也能真机测）

仓库里带了一个 Node 版服务器，逻辑与 Worker 完全相同，数据存在 `server/.dev-data.json`：

```powershell
node server/dev-server.mjs
```

启动后会打印电脑的局域网地址，例如：

```
App 填：http://&lt;电脑局域网IP&gt;:8787
管理口令：dev-admin
```

然后打包时指定这个地址：

```powershell
gradle ... "-PlicenseBaseUrl=http://&lt;电脑局域网IP&gt;:8787"
```

手机与电脑连同一个 WiFi 即可。管理页：`http://&lt;电脑局域网IP&gt;:8787/admin`。

---

## 五、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/activate` | `{ key, device, info? }` → 绑定并返回 token |
| POST | `/api/verify` | `{ key, device, token, info? }` → 校验，必要时续期并同步设备信息（系统 / APP 版本变化时更新） |
| GET | `/api/health` | 服务是否活着 |
| POST | `/admin/api/keys` | 生成密钥，`{ count, note }`，`count` 最多 20（管理页会自动分批） |
| GET | `/admin/api/keys?limit=50&cursor=…` | 分页列出密钥与绑定状态，管理页会自动翻页取全 |
| GET | `/admin/api/logs` | 最近 200 条生成 / 停用 / 解绑 / 删除 / 备注记录 |
| POST | `/admin/api/note` | 修改备注，`{ key, note }` |
| POST | `/admin/api/revoke` | `{ key, banned }` 停用 / 恢复 |
| POST | `/admin/api/unbind` | `{ key }` 解绑设备 |
| POST | `/admin/api/delete` | `{ key }` 删除密钥：仅未绑定 / 已解绑（`device` 为空）可删；已绑定返回 409 `still_bound` |
| GET | `/admin` | 管理页面 |

管理接口统一用 `Authorization: Bearer <ADMIN_TOKEN>`。

管理面另有几条防护：管理接口不开放 CORS、口令采用定长比较、同一 IP 连续 8 次口令错误会锁定 5 分钟、管理页带 CSP 与 `no-store`，生成 / 停用 / 解绑 / 删除都会写入审计日志。删除密钥不可恢复，管理页只对未绑定 / 已解绑（未使用）的行展示「删除」按钮并弹确认框。

---

## 六、已知限制

- **KV 不是强一致**：两台设备同时激活同一个密钥，理论上可能都成功（毫秒级窗口）。个人规模可以忽略；要严格可以改用 Durable Object。
- **免费额度**：KV 每天 10 万次读、1000 次写；激活/校验都是读，够用很久。
- **防不住改包**：有人反编译把校验删掉，任何纯客户端授权都拦不住。这里的目标是防「一个密钥到处传」，不是防专业破解。
- **试用次数记在本地**：清应用数据会重置 3 次试用。早期可以接受，量大了再改成服务端记账。

---

## 七、测试

```powershell
node --test server/worker.test.mjs
```

覆盖：密钥格式、首次激活、同机重激活、换机拒绝、token 篡改、token 过期、停用、解绑、删除（未绑定可删 / 已绑定拒绝 / 解绑后可删）、设备信息白名单与版本更新、管理接口鉴权、列表查询。
