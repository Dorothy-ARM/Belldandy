# Lapis-EN

## 导入与制卡

1. 在 AnkiDroid 打开 Lapis-EN.apkg。它会创建独立的 Lapis-EN 笔记类型和同名示例牌组，模型与牌组 ID 均与原版 Lapis 不同。无需替换或重命名日语模板。
2. 翻看 take off 示例卡，左右点按释义边缘或按方向键切换聚焦义项、首本词典和其他词典。示例标签为 Lapis_EN_sample。若要学习 take off，请先删除这条示例笔记，避免首字段查重。
3. 在 Belldandy 切到英语 Profile，打开设置里的 Anki，获取牌组和笔记类型。建议新增卡片格式，选择英语牌组与 Lapis-EN。已绑定的格式会保留原映射。
4. 若沿用旧格式，请核对 Expression 为 {expression}、SelectionText 为 {selection-or-sense}、ExpressionReading 为 {phonetic-transcriptions}、MainDefinition 为 {glossary-first}、Glossary 为 {glossary}。清空 ExpressionFurigana、PitchPosition 和 PitchCategories，ContextNote 暂留空。原版 Lapis 也能使用这些占位符。
5. 查词后点编号，再点一次取消。随后划选的文本优先。没有编号时可划选或长按词典名配合 {selected-glossary}。一词一卡，默认不开放重复。没有音标数据时读音栏为空。

## 来源及改动

基于 [donkuri/lapis f4eb29b](https://github.com/donkuri/lapis/tree/f4eb29bd4129ae1dde068c64cf6557b7603462dc)，沿用 GPL v3，见 LICENSE。保留上游 22 个字段的名称与顺序，末尾追加可选 ContextNote。英文语言标记与英中日字体栈、响应式字号和图文换行、直出例句、IPA 分隔、聚焦义项与按内容去重、可选语境栏为本分支改动。无 PitchPosition 时跳过声调处理。

## 从源码生成

使用 Python 3，安装 genanki 0.13.1 后执行以下命令。生成的包带一条自编示例，不含第三方词典数据。

    python -m pip install genanki==0.13.1
    python build.py Lapis-EN.apkg
