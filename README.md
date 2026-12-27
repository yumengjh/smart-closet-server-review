# 鱼搭后端评审版

鱼搭是一个数字衣柜。用户把衣物照片录入衣柜，可以修订识别结果、整理衣物，并把选中的衣物放到搭配画板上。后端负责管理账号边界、衣物和画板数据、媒体存储，以及异步图片任务。

本仓库提供截至 2026 年 12 月 26 日的后端源码评审快照，供评审阅读及核对工程实现。使用范围以 [评审许可](LICENSE) 为准。

## 从这里开始

| 评审内容 | 源码入口 |
| --- | --- |
| 快速入柜与衣物修订 | [QuickIntakeController](src/main/java/com/smartcloset/api/QuickIntakeController.java) · [GarmentRepository](src/main/java/com/smartcloset/garment/GarmentRepository.java) |
| 异步任务、资源许可与恢复 | [ProcessingExecutor](src/main/java/com/smartcloset/processing/ProcessingExecutor.java) · [ProcessingStore](src/main/java/com/smartcloset/processing/ProcessingStore.java) |
| 画板版本与搭配收藏 | [OutfitRepository](src/main/java/com/smartcloset/outfit/OutfitRepository.java) · [CollectionService](src/main/java/com/smartcloset/collection/CollectionService.java) |
| 登录、会话与资源归属 | [AuthController](src/main/java/com/smartcloset/security/AuthController.java) · [ClosetOwnership](src/main/java/com/smartcloset/security/ClosetOwnership.java) |
| 公告触达与反馈 | [AnnouncementDelivery](src/main/java/com/smartcloset/announcement/AnnouncementDelivery.java) · [FeedbackService](src/main/java/com/smartcloset/feedback/FeedbackService.java) |
| 助手调用的错误分类和重试 | [failure.ts](agent-runtime/src/failure.ts) · [retry.ts](agent-runtime/src/retry.ts) |
| 衣物、任务、画板及收藏的数据关系 | [数据样例](examples/README.md) |

[评审范围](REVIEW_COPY.md)说明源码裁剪、测试材料和数据来源。
