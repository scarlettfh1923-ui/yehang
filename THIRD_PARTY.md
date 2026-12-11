# 第三方数据与依赖

本仓库的代码以 MIT 许可证发布（见 LICENSE）。下面这些数据和依赖不在 MIT 覆盖范围内，按各自的许可证使用。

## 拼音数据（内嵌于 app/src/main/assets/index.html，文件内亦有声明）

- 单字读音与字表分级：Unicode Unihan 18.0.0。Copyright © 1991-2026 Unicode, Inc.，Unicode License v3（https://www.unicode.org/license.txt）。
- 词组读音：改编自 CC-CEDICT（MDBG 发布，https://www.mdbg.net/chinese/dictionary?page=cc-cedict），CC BY-SA 4.0（https://creativecommons.org/licenses/by-sa/4.0/）。本仓库中的词组数据是其改编，同以 CC BY-SA 4.0 提供；再分发这份数据时须署名并保持同许可。这一条只约束这份数据，不改变代码的 MIT 许可。

## 样书节录

内置《夜航船》《世说新语》《幽梦影》少量试读节录，原著为公版。底本参考维基文库（zh.wikisource.org），其标点与编辑贡献遵循 CC BY-SA 4.0 / GFDL，见各源页面。辅助解读为本项目编写。仓库不包含任何整本的书，用户导入的书只存在自己的设备上。

## 依赖

- AndroidX Core 1.15.0（Apache License 2.0），只用于分享图的 FileProvider。
- 字体不随包分发，使用系统宋体与无衬线字体。
- DeepSeek API 为可选的外部服务，使用者自备 Key，遵循其服务条款。
