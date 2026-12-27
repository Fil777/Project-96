Pr961 - MCP-сервер.
Pr962 - клиент, обращающийся к этому серверу, 
		а также к Ollama LLC и Qdrant для контекстного умного поиска.
Pr963 - терминальный клиент.

Запуск программ из app: ./gradlew pr96x --console=plain

Ещё запускается Qdrant:
	compose -f infra/qdrant-compose.yml up -d
Останавливается:
	compose -f infra/qdrant-compose.yml down
Дашборд Qdrant: http://localhost:6333/dashboard

--- 
Структура программ:

project-96/
├──	app/ 						← Программы и данные
│	├──	programs/                  ← Коды программ
│	│	├── shared/                    ← Общие для всех трёх программ
│	│	│   ├── AppConfig.java         ← Единый источник всех констант (PORT, URL, ключи)
│	│	│   └── RagEngine.java         ← Переиспользуемый RAG-движок (Qdrant + Ollama)
│	│	│
│	│	├── server/                    ← Pr961: MCP-сервер (был 1 файл → 8 файлов)
│	│	│   ├── Pr961McpServer.java    ← Точка входа, создание сервера
│	│	│   ├── McpRouter.java         ← Маршрутизация JSON-RPC (initialize, tools/list, tools/call)
│	│	│   ├── CallLog.java           ← Потокобезопасный журнал обращений
│	│	│   ├── data/
│	│	│   │   ├── ServerRecord.java  ← record для записей БД
│	│	│   │   └── SchoolDataStore.java ← Хранилище данных, загрузка из JSON
│	│	│   └── tool/
│	│	│       ├── ToolSpec.java      ← Спецификация инструмента
│	│	│       └── ToolRegistry.java  ← Реестр + генерация схем + executors
│	│	│
│	│	├── agent/                     ← Pr962: HTTP-агент (был 1 файл → 11 файлов)
│	│	│   ├── Pr962HttpAgent.java    ← Точка входа, HTTP-сервер
│	│	│   ├── WebDesk.java           ← interface агента
│	│	│   ├── FactExtractor.java     ← interface извлечения фактов
│	│	│   ├── AgentConfig.java       ← Системные инструкции
│	│	│   ├── StudentIdUtils.java    ← Утилиты для studentId
│	│	│   ├── control/
│	│	│   │   ├── ApprovalGate.java  ← Ворота подтверждения (был static class)
│	│	│   │   ├── AccessControl.java ← Whitelist/blacklist, denied/approved
│	│	│   │   └── ToolGuard.java     ← Обёртка над ToolExecutor
│	│	│   └── storage/
│	│	│       ├── FactsStore.java    ← Факты студентов в JSON (был static class)
│	│	│       └── DialogArchive.java ← Диалоги, ChatMemoryStore (был static class)
│	│	│
│	│	├── client/                    ← Pr963: CLI-клиент (был 1 файл → 1 файл)
│	│	│	└── Pr963McpReader.java    ← Интерактивный терминальный клиент
│	│   └── data/
│	│       ├── pr961-server-areas.json ← Описание структуры данных MCP-сервера
│	│       ├── pr961-server-data.json ← Данные для MCP-сервера
│	│       ├── pr962-facts-<student Id>.json ← Факты о студенте
│	│       └── pr962-dialog-<student Id>.json ← Диалоги со студентом
│	│
│	└──	build.gradle.kts			← build-скрипты (Gradle KTS)
│
└── infra/						← YML-файлы для запуска докер-приложений
	├── qdrant-compose.yml			← для Qdrant (RAG)
	└── jaeger-compose.yml			← для Jaeger (Tracing)

---
