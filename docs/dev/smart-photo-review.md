# smart_photo 功能评估清单(2026-12-20)

状态:功能端到端可用、真机验证稳定(`20:26` 之后多轮全链路成功)。以下为评估结论,暂不做修改;后续先做别的功能。

## 已定案/现状
- 一次调用返回:按 similarity 从高到低的前 N 张(id/name/uri/similarity),前 12 张附缩略图(ToolExecution.images),前 6 张内部 copy+share 直接进对话卡片。
- 索引/状态如实上报(已修 status 快照 bug,`indexedCount` 实时)。
- 无模型 -> `model_missing`;加载失败 -> `model_load_failed`。
- 进度追溯(onPhase 钩子/引擎广播)已整体回退,运行记录干净。

## 主要问题(未修)
1. 读工具做写操作:每次调用把前 6 张全尺寸图复制进 workspace 再 share;无去重/缓存,跨任务堆积重复文件,Read 风险分类失真。
   - 建议:media id 进程级去重;缺的才复制;或仅展示不落盘。
2. 索引不持久化 + 缩略图每次重解码:
   - 索引在进程内存,重启需重新加载模型+枚举+建索引(46 张约 1 分钟,MAX_INDEXED=600 静默上限)。
   - thumbnailOf() 每次搜索重读 12 张全图字节+解码。
   - 建议:向量+缩略图持久化或进程内缓存(按 id)。
3. handIntoConversation 是个 shim:一次性 ToolDef 拼 Args 调 shareFile 别扭;execute 里 runCatching 静默吞交付失败。
   - 建议:沙箱暴露直达 handFile(path,name,ws),失败数进结果。
4. 工具链升级连带改动较大(全项目必修):
   - Kotlin 2.1.20→2.3.21;AGP 8.7.3→9.1.1;Gradle 8.11.1→9.3.1(解锁 litertlm 0.21.0 / Java25 字节码)。
   - release 签名改用环境变量/local.properties + build-tools 最新目录;enableUnitTest 走 HasUnitTestBuilder;resvalues feature 开关;资源目录迁移。

## 次要/注意事项
- 无相似度下限:小相册"前 N"可能≈全部(0.6~0.68 全命中),排序正确相关性观感弱(与 gallery 一致)。
- limit 上限 50,缩略图只前 12,有纯元数据尾巴。
- cap.port.status 每次调用两次,带目录扫描。
- 测试覆盖:core 契约 6 用例过;引擎/内部 share/排序限额未覆盖(JVM 限制)。
- APK 体积:debug 262MB(tasks-retrieval + litertlm 多 ABI 原生库)。

## 验证命令
- ./gradlew :core:test --tests "com.wangzan101.mika.core.cap.photosearch.PhotoSearchToolTest" -x repoTest
- ./gradlew :app:assembleDebug
- adb install -r app/build/outputs/apk/debug/app-debug.apk
