# 本地文件管理模块设计文档（FileManagers）

## 1. 概述

`common.file` 模块旨在为项目提供一套**面向对象存储抽象、面向百万级以上海量文件、零外部依赖且高并发安全**的本地文件管理方案：

- **核心接口**：`top.werls.springboottemplate.common.file.FileManagers`
- **本地实现**：`top.werls.springboottemplate.common.file.impl.FileLocal`
- **HTTP 入口**：`top.werls.springboottemplate.system.controller.FileController`
- **自动装配**：`top.werls.springboottemplate.config.FileConfig`

所有文件均以 `(bucket, objectKey)` 作为逻辑唯一标识，彻底消除了传统的全盘递归扫描与 `java.io.File` 抽象泄漏，未来可无缝扩展 MinIO / S3 / OSS 实现。

---

## 2. 总体架构设计

围绕**零外部依赖、O(1) 确定性寻址、目录均衡分片、流式低内存、Virtual Threads 友好、兼容对象存储抽象**六大原则重构 `common.file` 模块：

```mermaid
flowchart TD
    Controller["FileController (REST API + Range 下载)"]
    Interface["FileManagers (统一对象存储接口)"]
    LocalImpl["FileLocal (本地高扩展实现)"]
    MinioImpl["Minio / S3 实现 (未来扩展)"]

    Strategy["StoragePathStrategy (可插拔目录分片策略)"]
    S1["DateHashShardingStrategy (默认: 日期+两级哈希)"]
    S2["CasShardingStrategy (内容寻址去重)"]
    S3["DirectPathStrategy (逻辑路径直映射)"]

    Validator["PathSecurityValidator (路径安全校验)"]
    Lock["Guava Striped ReadWriteLock (分段锁/不钉住虚拟线程)"]
    Cache["Caffeine 热元数据缓存"]
    MetaSPI["FileMetadataStore SPI (默认 NoOp, 可扩展 DB)"]
    Disk["本地磁盘 (.tmp 原子暂存 + 分片目录)"]

    Controller --> Interface
    Interface --> LocalImpl
    Interface -.-> MinioImpl
    LocalImpl --> Strategy
    Strategy --> S1
    Strategy --> S2
    Strategy --> S3
    LocalImpl --> Validator
    LocalImpl --> Lock
    LocalImpl --> Cache
    LocalImpl --> MetaSPI
    LocalImpl --> Disk
```

---

## 3. FileManagers 方法与内部执行逻辑

### 3.1 接口方法总览

| 分类 | 方法签名 | 复杂度 / 内存特征 | 核心职责 |
| :--- | :--- | :--- | :--- |
| **写入** | `put(InputStream, PutObjectRequest)` / `put(InputStream, String)` | $O(1)$ 寻址 / 恒定缓冲区（默认 64KB） | 流式暂存、单遍算哈希、原子落盘 |
| **读取** | `openStream(bucket, objectKey)` / `openStream(objectKey)` | $O(1)$ 寻址 / 缓冲流 | 流式顺序读取整文件 |
| **分片读** | `openRangeStream(bucket, objectKey, ByteRange)` | $O(1)$ `seek` / 零跳过字节 | 支持 HTTP 206 断点续传与大文件分片读 |
| **查询** | `exists(bucket, objectKey)` / `exists(objectKey)` | $O(1)$（优先命中内存缓存） | 判断对象是否存在 |
| **元数据** | `stat(bucket, objectKey)` / `stat(objectKey)` | $O(1)$（缓存 → SPI → 磁盘属性） | 获取大小、MIME、SHA-256、修改时间等 |
| **分页列举** | `list(bucket, prefix, cursor, limit)` | 仅加载单页 + 目录子树剪枝 | 海量文件字典序游标分页 |
| **流式遍历** | `walk(bucket, prefix)` | 懒加载 `Stream`（需关闭） | 后台迁移、对账、全量校验 |
| **复制** | `copy(srcBucket, srcKey, destBucket, destKey)` | 流式复制（支持跨桶） | 复用 `openStream` + `put` 原子写入 |
| **删除** | `delete(bucket, objectKey)` / `delete(objectKey)` | $O(1)$ + 向上裁剪空父目录 | 删文件、清缓存、同步 SPI |
| **批量删除** | `deleteBatch(bucket, Collection<String>)` | 逐项隔离，不中断批处理 | 返回成功/不存在/失败明细 |
| **维护** | `defaultBucket()` / `cleanupTempFiles(Duration)` / `pruneEmptyDirectories(bucket)` | 局部扫描 | 清理异常残留 `.part` 文件与空分片目录 |

---

### 3.2 各核心方法详细执行逻辑

#### 1) 写入：`put(InputStream inputStream, PutObjectRequest request)`

```mermaid
flowchart LR
    A["校验 bucket 与 contentLength 限额"] --> B["流式写入 .tmp/<uuid>.part"]
    B --> C{"是否需要 SHA-256?"}
    C -- "是 (computeHash 或 CAS)" --> D["单遍同步更新 MessageDigest"]
    C -- "否" --> E["仅统计字节数并校验 maxFileSize"]
    D --> F["按 StoragePathStrategy 决定 objectKey"]
    E --> F
    F --> G["获取 Striped 写锁 (bucket:key)"]
    G --> H["校验目录与符号链接安全"]
    H --> I{"CAS 且目标已存在?"}
    I -- "是" --> J["删除临时文件, 返回 deduplicated=true"]
    I -- "否" --> K["ATOMIC_MOVE 原子切入目标路径"]
    K --> L["更新 Caffeine 缓存与 FileMetadataStore"]
    J --> L
    L --> M["finally 兜底清理残留临时文件并释放锁"]
```

- **单遍流式写入 + 实时限额保护**：写入 `.tmp/<uuid>.part` 期间，每读满 64KB 缓冲区即累加字节数并校验 `maxFileSize`（若超过立即抛出 `FileSizeExceededException`），同时增量计算 SHA-256，全程不需要二次读取流，也不会将整文件缓冲到堆内存。
- **同挂载点原子落盘**：`.tmp` 目录位于 `baseDir` 下（与目标分片目录处于同一文件系统挂载点），`Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` 在底层是 $O(1)$ 的目录项重命名操作；若底层文件系统不支持原子移动则优雅降级为 `REPLACE_EXISTING`。任何异常都会在 `finally` 中删除临时文件，杜绝半截脏文件。
- **并发控制**：使用 Guava `Striped.readWriteLock(1024)`（内部为 `ReentrantReadWriteLock`，不会像 `synchronized` 那样钉住 Java 25 虚拟线程的载体线程），按 `bucket:objectKey` 分段加写锁，不同文件完全并发无竞争。

#### 2) 读取：`openStream` 与 `openRangeStream`

- **`openStream(bucket, objectKey)`**：
  1. 校验 `bucket` 与 `objectKey`，经策略解析为物理路径。
  2. 获取分段**读锁**，校验无符号链接逃逸且目标为普通文件，打开带 64KB 缓冲的 `InputStream` 后**立即释放读锁**。
  3. **为何不等流关闭再释放锁**：因为写入采用 `.tmp + ATOMIC_MOVE` 原子替换，POSIX/Linux 下已打开的文件描述符始终指向一致的旧/新 inode，不会出现读到半截数据的问题；提前释放读锁可避免慢速网络客户端长时间占用锁导致写饥饿或虚拟线程阻塞。
- **`openRangeStream(bucket, objectKey, ByteRange)`**：
  1. 校验 `offset >= 0`、`length >= 0` 及 `offset <= fileSize`。
  2. 打开 `FileChannel` 并调用 `channel.position(offset)` 实现 **$O(1)$ 零跳过定位**（不读取前面被跳过的字节）。
  3. 返回内部 `BoundedChannelInputStream`，严格限制最多读取 `Math.min(length, fileSize - offset)` 字节，并在 `close()` 时自动关闭底层 `FileChannel`。

#### 3) O(1) 查询与元数据：`exists` 与 `stat`

`stat(bucket, objectKey)` 采用**三级查询回退机制**：

1. **L1 — Caffeine 内存热缓存**：命中则直接返回，零磁盘系统调用（`stat()` syscall）。
2. **L2 — `FileMetadataStore` SPI**：加分段读锁并确认物理文件存在且无符号链接逃逸后，优先查询外部元数据存储（如接入 DB 后可还原原始文件名与自定义业务属性）。
3. **L3 — 磁盘文件属性**：回退读取 `Files.readAttributes(..., NOFOLLOW_LINKS)` 与 MIME 探测结果，构建 `FileMetadata` 并回填 Caffeine 缓存。

`exists(bucket, objectKey)` 同样优先检查 Caffeine 缓存，未命中再通过分段读锁 + `Files.isRegularFile(..., NOFOLLOW_LINKS)` 以 $O(1)$ 完成判定。

#### 4) 海量文件游标分页与流式遍历：`list` 与 `walk`

- **`list(bucket, prefix, cursor, limit)`**：
  1. **前缀目录直达**：若 `prefix` 包含 `/`（例如 `2026/12/08/`），直接定位到对应的最深已存在目录作为起点，瞬间跳过其余日期或分片目录。
  2. **严格字典序遍历**：递归进入每个目录时，仅列举当前目录的直接子项（分片后单目录通常仅几十至几百项），以 `isDirectory ? name + "/" : name` 作为排序键排序——保证目录与文件的访问顺序与完整 `objectKey` 的全局字典序完全一致。
  3. **双剪枝优化**：
     - **前缀剪枝**：若目录前缀 `dirPrefix` 既不以 `prefix` 开头，`prefix` 也不以 `dirPrefix` 开头，整棵子树直接跳过。
     - **游标剪枝**：若 `cursor.compareTo(dirPrefix) > 0 && !cursor.startsWith(dirPrefix)`，数学上可保证该目录下所有文件键均严格小于 `cursor`，整棵子树直接跳过。深翻页时无需扫描前面数十万文件。
  4. **早停机制**：收集到 `limit + 1` 条结果立即终止遍历；多出的一条用于精确判断 `hasMore`，并将第 `limit` 条的 `objectKey` 作为 `nextCursor` 返回。
- **`walk(bucket, prefix)`**：基于 `Files.walk(startDir)` 返回懒加载 `Stream<FileMetadata>`，自动跳过 `.tmp` 与符号链接，适合后台批量对账与迁移任务（调用方必须使用 `try-with-resources` 关闭）。

#### 5) 复制、删除与维护：`copy` / `delete` / `deleteBatch` / `cleanupTempFiles` / `pruneEmptyDirectories`

- **`copy`**：通过 `stat` 校验源文件存在后，以 `openStream` 流式读取并委托 `put` 原子写入目标位置，自动继承元数据、刷新目标缓存与 SPI。
- **`delete`**：获取分段写锁 → 校验无符号链接逃逸 → `Files.deleteIfExists` → 失效 Caffeine 缓存并同步调用 `metadataStore.delete` → 若开启 `pruneEmptyDirsOnDelete`，则沿父目录逐级向上尝试删除空叶子目录，遇到非空目录或到达 `bucketRoot` 立即停止。
- **`deleteBatch`**：对集合中每个键独立执行 `delete` 并隔离异常，汇总为 `BatchDeleteResult(deletedKeys, notFoundKeys, failedKeys)`，单条非法键或异常不会中断整批删除。
- **`cleanupTempFiles(olderThan)`**：扫描 `.tmp` 目录，仅清理最后修改时间早于 `now - olderThan` 的残留临时文件，避免误删正在上传中的活跃 `.part` 文件。
- **`pruneEmptyDirectories(bucket)`**：后序遍历（Post-Order）存储桶目录树，由底向上安全清理所有空分片子目录（永不删除 `bucketRoot` 本身），并发新写入导致非空时自动忽略 `DirectoryNotEmptyException`。

---

## 4. 目录分片策略与 CAS 模式分片原理

### 4.1 三种内置策略对比

| 策略 (`PathStrategyType`) | 对象键格式 | 目录分散度 | 适用场景 |
| :--- | :--- | :--- | :--- |
| **`DATE_HASH`（默认）** | `yyyy/MM/dd/h1/h2/<uuid32>[.ext]` | 每日 65,536 个叶子目录 | 通用业务文件上传、日志/附件归档，兼顾按日期前缀分页与海量分散 |
| **`CAS`（内容寻址）** | `h1/h2/<sha256>` | 全局 65,536 个叶子目录 | 存在大量重复文件的场景（头像、文档库、镜像/制品块），天然去重与秒传 |
| **`DIRECT`（直映射）** | `<caller-defined-key>` | 由调用方自行规划 | 类似 S3/MinIO 的逻辑路径直存（如 `tenant-a/2026/report.pdf`） |

---

### 4.2 CAS 模式分片原理详解

**CAS（Content-Addressable Storage，内容寻址存储）**的核心思想是：**文件的存储位置（对象键与物理路径）不再由文件名或随机 UUID 决定，而是完全由文件内容的加密哈希值（SHA-256）决定。**

#### 1) 为什么需要两级哈希分片？

在 Linux ext4 / XFS 或 NTFS 等本地文件系统中，如果将数百万个以 SHA-256 命名的文件直接平铺在同一个目录下：
- 单目录的目录项（dentry / B-tree）会急剧膨胀，导致 `open()`、`stat()`、`unlink()` 与 `readdir()` 性能严重退化；
- 高并发写入同一目录会争抢父目录 inode 锁，造成 I/O 吞吐瓶颈。

由于 SHA-256 输出的 64 位十六进制摘要（256 bit）具有极佳的**密码学雪崩效应与均匀分布特性**，任意不同内容的哈希前缀在 `00`～`ff` 上近似完全均匀随机分布。因此 `CasShardingStrategy` 取 SHA-256 的前 2 个字节（前 4 个十六进制字符）切分为两级子目录：

```text
假设某文件内容的 SHA-256 为：
  a3f9c281e7b04d12...（共 64 位小写十六进制字符）

切分规则：
  第 1 级目录 (h1) = sha256[0..2)  -> "a3"   (16² = 256 种可能)
  第 2 级目录 (h2) = sha256[2..4)  -> "f9"   (16² = 256 种可能)
  文件名           = 完整 64 位 sha256

最终对象键与磁盘物理路径：
  objectKey    = a3/f9/a3f9c281e7b04d12...
  physicalPath = <baseDir>/<bucket>/a3/f9/a3f9c281e7b04d12...
```

#### 2) 容量估算与均衡性

- **叶子目录总数**：$256 \times 256 = 65{,}536$ 个叶子目录（每级最多 256 个子目录，极利于操作系统目录缓存 dcache 命中）。
- **单目录负载**：
  - 存入 **100 万** 个不重复文件 → 平均每个叶子目录仅约 **15 个文件**；
  - 存入 **1,000 万** 个不重复文件 → 平均每个叶子目录仅约 **153 个文件**；
  - 存入 **1 亿** 个不重复文件 → 平均每个叶子目录约 **1,526 个文件**，仍远低于现代文件系统单目录的性能拐点。
- **无目录热点**：即使用户上传的文件名高度相似（如 `img_0001.jpg`、`img_0002.jpg`）或在同一秒集中写入，只要内容不同，SHA-256 前 4 位就会将其均匀打散到 65,536 个叶子目录中，天然分散父目录 inode 锁竞争。

#### 3) 单遍写入与去重流程

在流式上传场景下，服务端事先并不知道输入流的 SHA-256，因此 `FileLocal` 结合 `.tmp` 暂存区完成了**单遍流式计算 + 零重复落盘去重**：

```mermaid
sequenceDiagram
    participant Client as 调用方
    participant FL as FileLocal
    participant Tmp as ".tmp 暂存区"
    participant CAS as CasShardingStrategy
    participant Disk as "目标分片目录 (h1/h2)"

    Client->>FL: put(inputStream, request)
    FL->>Tmp: 流式写入 .tmp/<uuid>.part（同步计算 SHA-256）
    FL->>CAS: generateObjectKey(null, sha256)
    CAS-->>FL: 返回 h1/h2/<sha256>
    FL->>FL: 获取分段写锁 Striped(bucket:key)
    alt 目标文件 h1/h2/<sha256> 已存在
        FL->>Tmp: 删除临时文件（丢弃重复副本）
        FL-->>Client: 返回 FileMetadata(deduplicated = true)
    else 目标文件不存在
        FL->>Disk: ATOMIC_MOVE 原子切入 h1/h2/<sha256>
        FL-->>Client: 返回 FileMetadata(deduplicated = false)
    end
```

1. **相同内容天然去重**：无论两个文件原始文件名是什么（例如 `a.pdf` 与 `副本.pdf`），只要字节内容完全一致，计算出的 SHA-256 相同，第二次上传时检测到目标文件已存在，会直接删除临时文件并返回 `deduplicated = true`，物理磁盘上始终只保留一份副本。
2. **数据完整性自校验**：文件名本身即其 SHA-256 摘要，且可直接作为 HTTP `ETag` 返回给客户端用于强缓存校验，后台对账只需重算磁盘文件哈希并与文件名比对即可发现静默位翻转（bit rot）。
3. **双形态 Key 兼容寻址**：`CasShardingStrategy.normalizeObjectKey()` 同时接受完整分片键 `a3/f9/<sha256>` 与裸 64 位哈希 `<sha256>`：
   - 传入裸 64 位哈希时，自动推导并标准化为 `a3/f9/<sha256>`，实现 $O(1)$ 直达；
   - 传入分片键时，会校验 `h1 == sha256[0..2)` 且 `h2 == sha256[2..4)`，防止非法键伪造或落错分片目录。

#### 4) CAS 模式使用注意事项（删除与引用计数）

> [!WARNING]
> **纯本地无数据库模式下，CAS 不维护多业务引用计数。**
> 如果业务 A 和业务 B 先后上传了同一份内容，它们会共享同一个 `objectKey`。此时直接调用 `fileManagers.delete(bucket, key)` 会立即删除底层物理文件，导致另一方读取不到该文件。

**生产推荐做法**：
- 在业务数据库中注册自定义 `FileMetadataStore` Bean，保存 `(业务文件ID, 原始文件名, bucket, objectKey, sha256)` 映射关系；
- 上传时可先通过 `findBySha256` 判断实现前端/服务端**秒传**；
- 删除业务文件时仅删除业务记录，当且仅当该 `objectKey` 的数据库引用计数归零时，才调用 `fileManagers.delete(bucket, key)` 物理释放磁盘空间。

---

## 5. 配置与 HTTP 接口速查

### 5.1 `application.yml` 配置示例

```yaml
env:
  fileConfig:
    type: LOCAL                 # LOCAL / MINIO
    path: ./upload              # 本地存储根目录
    defaultBucket: default      # 默认存储桶
    pathStrategy: DATE_HASH     # 可选: DATE_HASH（默认）/ CAS / DIRECT
    computeHash: true           # 上传单遍计算 SHA-256（CAS 模式下强制开启）
    maxFileSize: 100MB          # 单文件大小上限
    pruneEmptyDirsOnDelete: true # 删除文件后自动向上裁剪空目录
    cache:
      enabled: true             # 是否启用 Caffeine 热元数据缓存
      maximumSize: 100000
      expireAfterWrite: 10m
```

### 5.2 REST API 端点（`FileController`）

| 方法与路径 | 参数 | 说明 |
| :--- | :--- | :--- |
| `POST /file/upload` | `file`、`bucket`（可选）、`key`（可选） | 上传文件并返回 `ResultData<FileMetadata>` |
| `GET /file/download` | `key`、`bucket`（可选）、`filename`（可选）、Header `Range` | 流式下载，支持 `ETag` 与 HTTP `206 Partial Content` / `416` |
| `GET /file/stat` | `key`、`bucket`（可选） | $O(1)$ 查询对象元数据 |
| `GET /file/list` | `bucket`、`prefix`、`cursor`、`limit` | 游标分页列举文件 |
| `DELETE /file` | `key`、`bucket`（可选） | 删除单个文件 |
| `POST /file/batch-delete` | `bucket`（可选）、Body `List<String>` | 批量删除并返回逐项成败结果 |
