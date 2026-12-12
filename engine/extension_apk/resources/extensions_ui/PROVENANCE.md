# chrome://extensions 页面资源来源

这些文件是上游 chrome://extensions 页面在 Thorium M159 中的真实构建产物，
不经过任何手工改写。用途是让扩展运行时以 Chrome 内嵌网页的形式承载与
Thorium 完全一致的扩展管理界面；Chromium 上游源码不做任何修改。

| 文件 | 来源 |
| --- | --- |
| `extensions.html` | 参考机 `org.cem.reference`（159.0.8154.58）的 `gen/chrome/extensions_resources.pak`，资源 `IDR_EXTENSIONS_EXTENSIONS_HTML` |
| `extensions.js` | 同一 pak 的资源 `IDR_EXTENSIONS_EXTENSIONS_ROLLUP_JS`（Ts 编译与 rollup 后的原版脚本） |
| `colors_light.css` | 参考机 `chrome://theme/colors.css?sets=ui,chrome` 的真实响应（浅色，`ThemeSource::GenerateColorsCss` 输出） |
| `colors_dark.css` | 同一 URL 在参考机深色模式（`ui_theme_setting=2`）下的真实响应 |
| `current_channel_logo.png` | 参考机 `chrome://theme/current-channel-logo` 的真实响应（32×32 PNG） |

`colors_light.css` 与 `colors_dark.css` 对应上游 `chrome://theme/colors.css`
的生成结果。上游生成依赖 `chrome/browser` 的颜色混合器，而扩展运行时的生产
闭包禁止引入浏览器产品目标，因此这里把参考构建的真实输出作为静态数据服务：
运行时按 `ui::NativeTheme::GetInstanceForWeb()->preferred_color_scheme()`
选择其一，等价于上游在对应外观下的输出。

重新采集方式：参考机开启 `--remote-debugging-port`，通过浏览器级 DevTools
会话打开 `chrome://extensions` / `chrome://theme/colors.css?sets=ui,chrome`
读取文本或 `fetch` 图片；pak 资源用 GRIT 解包工具按资源 id 提取。
