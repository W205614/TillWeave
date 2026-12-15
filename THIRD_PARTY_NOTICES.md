# 第三方组件说明

TillWeave 自有源码按 [MIT](LICENSE) 许可提供。外部包和镜像保留各自的许可。下表用于定位随应用运行的组件及其声明。具体版本请核对对应提交的依赖文件和实际制品。

## 浏览器

[Vue](https://github.com/vuejs/core) 的 reactivity、runtime-core、runtime-dom 和 shared 使用 MIT 许可，版权归 Yuxi (Evan) You 所有。依赖版本见 [package-lock.json](web/package-lock.json)。生产构建使用 [Vite 的许可清单](https://vite.dev/config/build-options#build-license)，把打入浏览器代码的组件名、版本和许可全文写入 `web/dist/licenses.txt`，Web 服务以 `/licenses.txt` 提供该文件。分发静态资源时一并保留。

## Java API

依赖来源见 [pom.xml](api/pom.xml)。打包后可用 `jar tf` 查看 `BOOT-INF/lib/` 下的依赖，并检查各依赖的 `META-INF` 与对应版本 POM 中的许可和声明。

| 组件 | 许可及说明 |
| --- | --- |
| Spring Boot、Spring Framework、Spring Security、Tomcat、Micrometer | Apache-2.0，保留各模块附带的 BSD 等第三方声明 |
| HikariCP、Jackson、SnakeYAML、JSpecify、Commons Logging、Log4j | Apache-2.0 |
| PostgreSQL JDBC | BSD-2-Clause，保留驱动附带的第三方声明 |
| SLF4J、Checker Qual | MIT |
| [Logback](https://logback.qos.ch/license.html) | EPL-2.0 或 LGPL-2.1 |
| Jakarta Annotations API | EPL-2.0 或 GPL-2.0 含 Classpath Exception，详见包内许可 |

## Python

[Worker](worker/requirements.txt) 使用 [Psycopg](https://github.com/psycopg/psycopg) 和 psycopg-binary（LGPL-3.0）。二进制 wheel 另含 libpq 等原生库，核对目标平台 wheel 附带的许可和源码来源。

[只读调查服务](agent/requirements.txt) 使用 FastAPI、Pydantic、AnyIO、h11 等 MIT 组件，Starlette、Uvicorn、HTTPX、HTTPCore、Click、idna 等 BSD-3-Clause 组件，以及 certifi（MPL-2.0）和 typing_extensions（PSF-2.0）。保留各发行包的 `.dist-info` 及许可文件。

## 容器和分发

基础镜像及其摘要见 [Compose](compose.yml) 和各服务的 Dockerfile（[API](api/Dockerfile)、[Web](web/Dockerfile)、[Worker](worker/Dockerfile)、[调查服务](agent/Dockerfile)）。构建工具、操作系统包、JRE、Python、Nginx、PostgreSQL 及其辅助程序各有独立的许可和源码来源。数据库镜像包含 gosu 等组件。

分发镜像前，按目标架构和最终摘要复核软件清单、许可证全文、版权和 NOTICE，以及需要随附或提供的对应源码和获取方式。此处的索引仅描述源码仓库与构建方式。
