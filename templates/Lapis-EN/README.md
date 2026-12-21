# Lapis-EN

## 导入与制卡

1. 在 AnkiDroid 打开 Lapis-EN.apkg。它会创建独立的 Lapis-EN 笔记类型和同名示例牌组，模型与牌组 ID 均与原版 Lapis 不同。无需替换或重命名日语模板。
2. 翻看 take off 示例卡，左右点按释义边缘或按方向键切换聚焦义项、首本词典和其他词典。示例标签为 Lapis_EN_sample。若要学习 take off，请先删除这条示例笔记，避免首字段查重。
3. 在 Belldandy 切到英语 Profile，打开设置里的 Anki，获取牌组和笔记类型。建议新增卡片格式，选择英语牌组与 Lapis-EN。在英语 Profile 中选择 Lapis-EN 时，空映射和完整未修改的内置预设会套用英语推荐映射。刷新已绑定格式或手改过字段时保留原映射。
4. 若沿用旧格式，请核对 Expression 为 {expression}、SelectionText 为 {selection-or-sense}、ExpressionReading 为 {phonetic-transcriptions}、MainDefinition 为 {glossary-first}、Glossary 为 {glossary}。清空 ExpressionFurigana、PitchPosition 和 PitchCategories，ContextNote 暂留空。原版 Lapis 也能使用这些占位符。
5. 查词后点编号，再点一次取消。随后划选的文本优先。没有编号时可划选或长按词典名配合 {selected-glossary}。一词一卡，默认不开放重复。没有音标数据时读音栏为空。

### 大词条与旧卡片

直接连接 AnkiDroid 或 kuma3 时，编辑器预览会传递所有字段。英语导出会自动清理词典 CSS 注释与当前片段未使用的样式规则、保留 `@supports` / `@media` / `@container` 等条件样式，并为选中的单义项保留祖先容器作用域；标准 Lapis-EN 直连还会移除冗余的内部跳转与未引用标签类。整条笔记按 96 Ki 个 UTF-16 码元估算（并在媒体替换与外字样式补齐后复检），优先保留聚焦义和完整原句。启用卡片类型开关或把 SentenceAudio 改为 `{sentence-audio}` 仍适用。超过传输预算时，先从汇总页剔除已包含在首本词典中的重复内容以尽量保住多本词典，仍超限时再依次省略汇总页或首本词典（必要时保留其他词典或聚焦义）。制卡成功后不会弹出确认框。没有可保留的释义时，请先点选一个义项再制卡。自定义映射不会自动删减。AnkiConnect 不受这项预算限制。

默认正面显示单词和原句，背面在释义前显示原句，音频键放在读音下方。从早期 23 字段版本升级旧 `Lapis-EN` 笔记类型时，请先在笔记类型字段末尾添加 `ShortSentence` 字段，再更新 `Lapis-EN` 的正面、背面与样式（缺少该字段会导致新版正面模板校验失败）。模板更新不会补齐旧卡被截断的 Sentence，也不会缩小已经保存的字段。替换前请备份自己修改过的模板。重新导入示例牌组时，客户端可能保留现有模板。

## 来源及改动

基于 [donkuri/lapis f4eb29b](https://github.com/donkuri/lapis/tree/f4eb29bd4129ae1dde068c64cf6557b7603462dc)，沿用 GPL v3，见 LICENSE。保留上游 22 个字段的名称与顺序，末尾追加可选 ContextNote 与 ShortSentence（正面优先展示短句并可点按展开完整原句，背面与音频卡始终展示完整原句）。英文语言标记与英中日字体栈、响应式字号和图文换行、直出例句、IPA 分隔、聚焦义项与按内容去重、可选语境栏为本分支改动。无 PitchPosition 时跳过声调处理。

## 从源码生成

使用 Python 3，安装 genanki 0.13.1 后执行以下命令。生成的包带一条自编示例，不含第三方词典数据。

    python -m pip install genanki==0.13.1
    python build.py Lapis-EN.apkg
