<div align="right">
  <a href="skill/SKILL.md">Project Rules</a>
</div>

<div align="center">
  <img src="images/avbox.svg" width="120" alt="TaoBox"/>
  <br/>

# TaoBox

> TaoBox 是一款开源的安卓竖屏视频播放器框架，支持订阅源解析、直播、弹幕、离线缓存、悬浮窗画中画、内嵌播放等能力。手机 / 平板自适应布局，基于 Android 构建。

## 简介

TaoBox 是一个面向移动端的视频播放器框架，默认不内置任何影视内容，用户通过自行添加第三方源（订阅链接 / 配置导入）来播放。主要能力包括：

- **订阅源**：支持 CatVod / 弹弹play 等多类订阅源，源配置导入、本地管理
- **播放**：内嵌小窗起播 + 横屏放大，悬浮窗画中画，手势控制
- **弹幕**：弹幕搜索与加载，支持公共 API 免配置，弹弹play 需填 AppId/Secret
- **离线缓存**：直链 / HLS 缓存下载，多线程并发
- **直播**：直播频道、EPG 电子节目指南
- **个性化**：主题取色（莫奈动态取色）、玻璃拟态、自定义动画

## 上游

本项目基于上游 [AVBox](https://github.com/XiaochangXu/AVBox) 开发，在上游基础上进行了大量重构与功能移植：

- 悬浮窗画中画（自绘、等旋转建窗、动画过渡）
- 详情页内嵌播放 + morph 飞行海报动画
- 弹层跟随点击弹出、播放页背景模糊
- 弹幕公共 API 免配置兼容
- 详情秒进、历史合并、追剧清空等优化

上游项目版权归原作者所有，相关权利请见上游仓库。本项目代码以 **AGPL-3.0** 开源，详见根目录 `LICENSE`。

## 构建

需要 Android SDK + NDK。使用 GitHub Actions 自动构建 Android APK：

```bash
./gradlew assembleRelease
```

构建产物位于 `app/build/outputs/apk/release/`。

## 截图展示

<table>
  <tr>
    <td align="center"><img src="images/1.jpg" width="270"/><br/><sub>首页</sub></td>
    <td align="center"><img src="images/2.jpg" width="270"/><br/><sub>播放页</sub></td>
    <td align="center"><img src="images/3.jpg" width="270"/><br/><sub>历史页</sub></td>
    <td align="center"><img src="images/4.jpg" width="270"/><br/><sub>设置页</sub></td>
   </tr>
</table>

<p align="center">
  <img src="images/5.jpg" alt="首页"/>
  <br/><sub>宽屏首页</sub>
</p>

## 免责声明

TaoBox 仅提供播放界面、源配置管理和本地播放能力，默认不预置、不内置、不提供任何影视内容、直播频道或第三方解析接口。用户自行添加的第三方源的合法性、准确性由源提供方和用户自行判断并承担责任。使用本软件请遵守所在国家或地区的法律法规。

## License

AGPL-3.0
