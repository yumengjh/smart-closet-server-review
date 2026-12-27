# 合成数据样例

[closet.json](closet.json) 用两件虚构衣物展示入柜、图像处理、搭配保存与收藏的关系。字段是源码数据结构的节选，供对照阅读。样例无需连接服务，不包含图像、账号信息或数据库导出。

| 样例字段 | 含义 |
| --- | --- |
| `garments[].id` 和 `displayAssetId` | 衣物及其显示素材的标识 |
| `processingTasks[].garmentId` | 处理任务关联的衣物，示例包含已成功和待处理状态 |
| `outfits[].scene.elements` | 画板上选中的衣物、素材及摆放位置 |
| `collections[].items[].refId` | 收藏中的已保存搭配标识 |

对应的工程入口见[评审首页](../README.md)。
