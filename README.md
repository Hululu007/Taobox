<div align="right">
  <a href="skill/SKILL.md">Project Rules</a>
</div>

<div align="center">
  <img src="images/taobox.png" width="120" alt="TaoBox"/>
  <br/>

# TaoBox

> 安卓竖屏影视播放器，基于 AVBox 二次开发。

## 主要功能

- **订阅源**：导入第三方源（CatVod jar/js、Python 爬虫），支持多仓订阅（txt 聚合），分类、搜索、详情选集
- **播放**：内嵌小窗起播、横屏放大、悬浮画中画（双指拖动缩放）、手势控制（进度/亮度/音量/长按加速）
- **弹幕**：自动加载 + 手动搜索，支持公共 API，弹弹play 可自填凭据
- **直播**：直播频道 + EPG 节目指南
- **离线缓存**：直链 / HLS 多线程下载，断点续传
- **备份恢复**：本地备份 + WebDAV 云备份
- **个性化**：动态取色、玻璃拟态界面、自定义启动图

## 上游

基于上游 [AVBox](https://github.com/XiaochangXu/AVBox) 二次开发。本项目代码以 **AGPL-3.0** 开源，详见根目录 `LICENSE`。本仓库为私有自用，不公开分发。

## 构建

```bash
./gradlew assembleRelease
```

## 免责声明

TaoBox 仅提供播放界面与源配置管理，默认不内置任何影视内容。用户自行添加的第三方源的合法性与准确性由用户自行判断并承担责任，请遵守所在国家或地区的法律法规。
