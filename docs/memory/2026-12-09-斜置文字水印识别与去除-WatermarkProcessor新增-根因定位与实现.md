# opendataloader-pdf 任务记忆 — 2026-12-09（斜置文字水印识别与去除）

## 目标（Goal）

- `docs/pdf/202612081796643943416052778.pdf`（8 页，银行间市场/债券文件）第 2–5 页带文字水印，要求识别出来并从解析结果中去除，且不能误删正文、表格与旋转表头。
- 默认开启，并留出关闭开关：检测按“文字方向”而不是按“文案内容”判，个别文档会把旋转标注一起删掉，需要能关。

## 现象（Symptom）

- 未处理时每页 22 个文本 chunk 里 16 个是水印（`NAFMII` 等斜置文案），混进 text / json / html / markdown 输出，与正文交替出现，markdown 里同一段还能看到“水印 + 正文”两套文字。
- 水印文案跨页不一致、位置也不固定，用“重复文本值”类判据覆盖不到；只按内容匹配又会误伤正文（正文里确实出现 `NAFMII` 这个缩写）。

## 问题原因（Root Cause）

1. 该水印是**斜置文本层**：PDFBox 解析出的 `TextChunk` 保留基线倾角 `getSlantDegree()`，水印约 45°，正文 `isHorizontalText()`、竖排表头约 90°，三者用倾角即可严格区分。
2. 既有过滤链（hidden-text / off-page / tiny / hidden-ocg / background）只看几何与颜色，不看文字方向，水印因此原封不动留在 `contents` 里。
3. 时序陷阱：若先做 chunk / 段落合并，水印会被并进段落并继承段落倾角，之后再也分不出来——必须在合并之前删。

## 已实现方案

新增 `java/opendataloader-pdf-core/src/main/java/org/opendataloader/pdf/processors/WatermarkProcessor.java`（148 行，无状态工具类）：

- `filterWatermarks(int pageNumber, List<IObject> contents)`：只统计 `TextChunk`；命中直接 `contents.set(index, null)`，由 `DocumentProcessor.removeNullObjectsFromList` 紧凑化（与相邻过滤 pass 的同一约定）；不写 PDF，只改内存内容。
- `isDiagonalText(TextChunk)`：`isHorizontalText() || isVerticalText()` 为真即 false；否则看倾角绝对值，`HORIZONTAL_SLANT_TOLERANCE_DEGREES = 0.5`（0°/180° 归为水平，容忍 producer 造成的轻微斜扫），`VERTICAL_SLANT_TOLERANCE_DEGREES = 1.0`（90° 归为竖排表头，放宽是因为旋转表头常差零点几度），其余一律视为斜置。
- 整页保护：斜置 chunk 占本页文本 chunk 比例 ≥ `ROTATED_PAGE_DIAGONAL_SHARE = 0.9` 时判为“整页被旋转”（倾斜扫描件，文本层跟着斜），打 WARNING 且一个不删。实测本文件签字页是 16/22 = 73%，仍在阈值以下。

接入点 `ContentFilterProcessor`（`filterContent`）：在 `SymbolFontMapper.normalizeSymbolFontText` 之后、`removeOverprintedTextChunks` 与任何 chunk / 段落合并之前。

配置面：

- `FilterConfig.filterWatermark` 默认 `true`，getter/setter 带完整 javadoc（写明“激进：单次出现也删，旋转标注会一并丢，可用开关关闭”）。
- CLI `--content-safety-off watermark`；`--content-safety-off all` 同样包含它；新增常量 `CONTENT_SAFETY_OFF_SUPPORTED_VALUES` 统一三处错误文案，避免字符串漂移。
- `options.json` 与 node / python 的生成文件同步（`cli-options.generated.ts`、`convert-options.generated.ts`、`cli_options_generated.py`、`convert_generated.py`，每个文件只改一行描述；完整重新生成会带出仓库里既有的其它未同步选项，本次刻意不带入）。

## 验证

- 真实文件（`java -jar java/opendataloader-pdf-cli/target/opendataloader-pdf-cli-0.0.0-shaded.jar docs/pdf/202612081796643943416052778.pdf -f json -o tmp_hf`）：
  - 日志 `Page 2/3/4/5: removed 16 diagonal text watermark chunk(s)`；
  - 全页文本 `NAFMII` 命中 0 次；`交通银行股份有限公司`（4 次）、`2026年12月7日`（1 次）、`召集人`（12 次）、`授权委托书` 均在；html / js / markdown 同样干净。
- 单测 `WatermarkProcessorTest`（8 个）：`diagonalSlantIsTheOnlySlantClassifiedAsWatermark`、`filterRemovesDiagonalChunksAndKeepsTheRest`、`filterOnUnrotatedPageLeavesContentsUntouched`、`sparsePageStillLosesItsWatermark`、`pageWhoseTextIsEntirelyDiagonalIsLeftAlone`、`diagonalShareAtTheThresholdIsTreatedAsRotatedPage`、`extractionDropsDiagonalWatermarkAndKeepsBodyText`、`contentSafetyOffKeepsTheDiagonalWatermark`。后两个用真实 PDFBox 文档（`PDType1Font` + 旋转 `Matrix` 写斜置文本）跑端到端。
- CLI 侧 `CLIOptionsContentSafetyTest` 新增 3 个：`watermarkFilterIsOnByDefault`、`contentSafetyOffWatermarkKeepsDiagonalText`、`contentSafetyOffAllAlsoDisablesWatermarkFilter`。

## 取舍与风险

- 按方向判、不看内容，因此**刻意激进**：某文档只在一处使用旋转文本（坐标轴标题、旋转注释），这条文字也会丢，需 `--content-safety-off watermark`。
- 不采用“重复值”判据：水印文案跨页不同，且正文里可能出现同名词，值判据会误伤。
- 90% 阈值是双向权衡：太低会把旋转扫描页当水印清空，太高会把密水印页留下来。

## 相关记忆

- `docs/memory/2026-09-24-PDF叠字重复绘制去重removeOverprintedTextChunks根因定位与修复.md`（相邻过滤 pass 的约定：置 null + `removeNullObjectsFromList`）
- `docs/memory/2026-10-10-PDF每页JSON新增文档级header_and_footer字段-页眉页脚文本收集与页码忽略-实现与回归.md`
