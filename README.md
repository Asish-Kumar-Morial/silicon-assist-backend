<div align="center">

<br />

```
  ███████╗██╗██╗     ██╗ ██████╗ ██████╗ ███╗   ██╗ █████╗ ███████╗███████╗██╗███████╗████████╗
  ██╔════╝██║██║     ██║██╔════╝██╔═══██╗████╗  ██║██╔══██╗██╔════╝██╔════╝██║██╔════╝╚══██╔══╝
  ███████╗██║██║     ██║██║     ██║   ██║██╔██╗ ██║███████║███████╗███████╗██║███████╗   ██║
  ╚════██║██║██║     ██║██║     ██║   ██║██║╚██╗██║██╔══██║╚════██║╚════██║██║╚════██║   ██║
  ███████║██║███████╗██║╚██████╗╚██████╔╝██║ ╚████║██║  ██║███████║███████║██║███████║   ██║
  ╚══════╝╚═╝╚══════╝╚═╝ ╚═════╝ ╚═════╝ ╚═╝  ╚═══╝╚═╝  ╚═╝╚══════╝╚══════╝╚═╝╚══════╝   ╚═╝
```

### ✦ Backend ✦

*RAG engine · REST API · AI inference · Vector search*

<br />

[![Java](https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.x-6DB33F?style=flat-square&logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Spring AI](https://img.shields.io/badge/Spring_AI-RAG-6DB33F?style=flat-square&logo=spring&logoColor=white)](https://spring.io/projects/spring-ai)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-PgVector-4169E1?style=flat-square&logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Ollama](https://img.shields.io/badge/Ollama-Mistral-000000?style=flat-square&logo=ollama&logoColor=white)](https://ollama.ai/)
[![Docker](https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square&logo=docker&logoColor=white)](https://docs.docker.com/compose/)
[![License](https://img.shields.io/badge/License-MIT-22c55e?style=flat-square)](./LICENSE)

<br />

---

</div>

<br />

## ✦ Overview

The **SiliconAssist Backend** is the intelligence core of Silicon University's campus assistant. It orchestrates the full Retrieval-Augmented Generation (RAG) pipeline — from ingesting institutional PDF documents to streaming context-grounded AI responses — all secured behind JWT-based authentication and role-based access control.

> *PDF in → chunks → embeddings → vector store → semantic search → Mistral LLM → streamed answer.*

Built on **Spring Boot 3**, **Spring AI**, and **Ollama**, every response is grounded in verified university documents rather than relying on pre-trained model knowledge, eliminating hallucinations in academic contexts.

<br />

## ✦ Architecture

```
┌─────────────────────────────────────────────────────────────────────┐
│                         CLIENT (React Frontend)                     │
└───────────────────────────────┬─────────────────────────────────────┘
                                │  HTTPS / REST + SSE
┌───────────────────────────────▼─────────────────────────────────────┐
│                        SPRING BOOT APPLICATION                      │
│                                                                     │
│   ┌──────────────┐   ┌──────────────┐   ┌───────────────────────┐  │
│   │ Auth Layer   │   │  REST APIs   │   │   RAG Orchestrator    │  │
│   │ JWT + Spring │   │  Controllers │   │   QueryService        │  │
│   │ Security     │   │  + Filters   │   │   + StreamService     │  │
│   └──────────────┘   └──────────────┘   └──────────┬────────────┘  │
│                                                     │               │
│          ┌──────────────────────────────────────────┤               │
│          │                                          │               │
│   ┌──────▼──────┐   ┌─────────────┐   ┌────────────▼───────────┐  │
│   │  Keyword    │   │  Embedding  │   │   Vector Similarity    │  │
│   │  Search     │   │  Service    │   │   Search (PgVector)    │  │
│   │  (JDBC)     │   │  mxbai-     │   │   + MMR Re-ranking     │  │
│   └─────────────┘   │  embed-large│   └────────────────────────┘  │
│                      └──────┬──────┘                               │
└─────────────────────────────┼───────────────────────────────────────┘
                              │
        ┌─────────────────────┼──────────────────────┐
        │                     │                      │
┌───────▼──────┐   ┌──────────▼──────┐   ┌──────────▼──────┐
│  PostgreSQL  │   │    PgVector     │   │  Ollama Service  │
│  (users,     │   │  (embeddings,   │   │  Mistral LLM     │
│  sessions,   │   │   vector_store) │   │  mxbai-embed-    │
│  chat_hist.) │   └─────────────────┘   │  large           │
└──────────────┘                         └──────────────────┘
        ▲
        │
┌───────┴──────┐
│   Docling    │
│  (PDF parse  │
│  + extract)  │
└──────────────┘
```

<br />

## ✦ Features

| Feature | Description |
|---|---|
| 🧠 **RAG Pipeline** | Full retrieval-augmented generation with verified PDF knowledge base |
| 📄 **PDF Ingestion** | Docling-powered text + table extraction, chunking, and vector indexing |
| 🔍 **Hybrid Search** | Keyword SQL search + PgVector semantic similarity, fused with MMR re-ranking |
| ⚡ **SSE Streaming** | Token-by-token answer delivery via Server-Sent Events |
| 🔐 **JWT Auth** | Stateless access tokens + refresh token rotation |
| 🛡️ **Role-Based Access** | `ADMIN` and `USER` role separation across all endpoints |
| 💾 **Chat History** | Per-session conversation persistence for authenticated users |
| 🐳 **Docker Compose** | One-command spin-up of all services (PostgreSQL, PgVector, Docling) |
| ⚠️ **Graceful Errors** | Ollama unavailability, expired tokens, and malformed PDFs handled cleanly |

<br />

## ✦ Tech Stack

```
Language             →  Java 21
Framework            →  Spring Boot 3.x
AI Integration       →  Spring AI
Security             →  Spring Security + JWT (jjwt)
Database             →  PostgreSQL 16
Vector Store         →  PgVector (HNSW index, cosine distance)
LLM Runtime          →  Ollama
Chat Model           →  Mistral
Embedding Model      →  mxbai-embed-large (1024 dimensions)
PDF Parsing          →  Docling (sidecar service) + Tabula (fallback)
Containerization     →  Docker Compose
Build Tool           →  Maven
Boilerplate          →  Lombok
ORM                  →  Spring Data JPA + Spring JDBC
```

<br />

## ✦ Project Structure

```
siliconassist-backend/
│
├── src/main/java/com/siliconassist/
│   │
│   ├── config/
│   │   ├── SecurityConfig.java         # Spring Security filter chain
│   │   ├── VectorStoreConfig.java      # PgVector store bean (HNSW, cosine)
│   │   └── JwtConfig.java              # Token signing + expiry config
│   │
│   ├── controller/
│   │   ├── AuthController.java         # /api/auth/** — register, login, refresh
│   │   ├── RagController.java          # /api/rag/public/** — guest queries + SSE
│   │   ├── ChatController.java         # /api/chat/** — authenticated sessions
│   │   └── AdminController.java        # /api/admin/** — documents + users
│   │
│   ├── service/
│   │   ├── QueryService.java           # Core RAG orchestration
│   │   ├── DocumentIngestionService.java # PDF chunking + embedding + indexing
│   │   ├── EmbeddingService.java       # mxbai-embed-large wrapper
│   │   ├── KeywordSearchService.java   # JDBC keyword retrieval
│   │   ├── MmrRerankingService.java    # MMR diversity re-ranking
│   │   ├── AuthService.java            # Registration, login, token logic
│   │   └── ChatHistoryService.java     # Session + message persistence
│   │
│   ├── security/
│   │   ├── JwtAuthenticationFilter.java
│   │   ├── JwtTokenProvider.java
│   │   └── UserDetailsServiceImpl.java
│   │
│   ├── model/                          # JPA entities
│   │   ├── User.java
│   │   ├── Role.java
│   │   ├── RefreshToken.java
│   │   ├── ChatSession.java
│   │   └── ChatHistory.java
│   │
│   ├── repository/                     # Spring Data JPA repos
│   ├── dto/                            # Request/response DTOs
│   └── exception/                      # Global exception handler
│
├── src/main/resources/
│   ├── application.yml                 # Main config
│   └── application-docker.yml          # Docker-specific overrides
│
├── docker-compose.yml                  # PostgreSQL + PgVector + Docling
├── pom.xml
└── README.md
```

<br />

## ✦ Getting Started

### Prerequisites

| Requirement | Version |
|---|---|
| Java | 21+ |
| Maven | 3.9+ |
| Docker & Docker Compose | latest |
| Ollama | latest |

<br />

### 1 · Start infrastructure services

```bash
docker-compose up -d
```

This starts:
- **PostgreSQL 16** with the `pgvector` extension on port `5432`
- **Docling** PDF extraction sidecar on port `5001`

<br />

### 2 · Pull AI models via Ollama

```bash
# Start Ollama (if not already running)
ollama serve

# Pull the chat model
ollama pull mistral

# Pull the embedding model
ollama pull mxbai-embed-large
```

<br />

### 3 · Configure environment

```bash
cp src/main/resources/application.yml.example src/main/resources/application.yml
```

Key properties to verify:

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/siliconassist
    username: postgres
    password: your_password

  ai:
    ollama:
      base-url: http://localhost:11434
      embedding:
        options:
          model: mxbai-embed-large
      chat:
        options:
          model: mistral
          temperature: 0.05
          num-ctx: 1536
          num-predict: 80

    vectorstore:
      pgvector:
        index-type: HNSW
        distance-type: COSINE_DISTANCE
        dimensions: 1024
        initialize-schema: true

app:
  jwt:
    secret: your_jwt_secret_key_here
    access-token-expiry: 900000       # 15 minutes
    refresh-token-expiry: 604800000   # 7 days

docling:
  base-url: http://localhost:5001
```

<br />

### 4 · Build & run

```bash
# Build
mvn clean install -DskipTests

# Run
mvn spring-boot:run
```

The API will be available at `http://localhost:8080`.

<br />

## ✦ API Reference

### Auth

```
POST   /api/auth/register          Register a new user
POST   /api/auth/login             Login → access + refresh tokens
POST   /api/auth/refresh           Refresh access token
POST   /api/auth/logout            Invalidate refresh token
```

### RAG (Public — no auth required)

```
POST   /api/rag/public/query               Synchronous RAG query
POST   /api/rag/public/query/stream        Streaming RAG query (SSE)
GET    /api/rag/public/health              Ollama + vector store status
```

### Chat (Authenticated)

```
GET    /api/chat/sessions                  List all sessions for current user
POST   /api/chat/sessions                  Create a new chat session
GET    /api/chat/sessions/:id              Get session with full message history
DELETE /api/chat/sessions/:id              Delete a session
POST   /api/chat/query/stream              Authenticated streaming query (SSE)
```

### Admin — Documents

```
POST   /api/admin/documents/upload         Upload + index a PDF document
GET    /api/admin/documents                List all indexed documents
DELETE /api/admin/documents/:fileName      Remove document + its embeddings
```

### Admin — Users

```
GET    /api/admin/users                    List all registered users
PUT    /api/admin/users/:id                Update user role / status
DELETE /api/admin/users/:id                Delete a user
```

<br />

## ✦ RAG Pipeline — Deep Dive

```
① Admin uploads PDF
        │
        ▼
② Docling extracts text sections + tables
        │
        ▼
③ Text split into sentence-level chunks
   (deduped, hard-truncated, metadata attached)
        │
        ▼
④ mxbai-embed-large generates 1024-dim vectors
        │
        ▼
⑤ Vectors stored in PgVector (HNSW index)
        │
══════════════════════════════════════
   QUERY TIME
══════════════════════════════════════
        │
⑥ User submits question
        │
        ├─── Keyword path: SQL ILIKE search for exact-match sections
        │                   (hostel fees, program intake, credits…)
        │
        └─── Vector path:  embed question → cosine similarity search
                           topK=5 chunks at threshold 0.4
                           (fallback to 0.25 if empty)
        │
⑦ Merge keyword + vector results, deduplicate
        │
        ▼
⑧ MMR re-ranking → top 2 diverse, relevant chunks
        │
        ▼
⑨ Prompt assembled: system instructions + context + question
        │
        ▼
⑩ Mistral LLM generates answer (temperature=0.05)
        │
        ▼
⑪ Response streamed token-by-token via SSE
        │
        ▼
⑫ Authenticated users: answer saved to chat_history
```

<br />

## ✦ Database Schema

```sql
-- Core user tables
users           (id, name, email, password, provider, enabled, created_at, updated_at)
roles           (id, name)
user_roles      (user_id, role_id)
refresh_tokens  (id, token, user_id, expiry_date, created_at)

-- Chat persistence
chat_sessions   (id, user_id, title, created_at, updated_at)
chat_history    (id, user_id, session_id, question, answer, found_in_context)

-- Vector store (managed by Spring AI)
vector_store    (id, content, metadata, embedding vector(1024))
```

<br />

## ✦ Docker Compose Services

```yaml
services:

  postgres:                         # PostgreSQL 16 + pgvector extension
    image: pgvector/pgvector:pg16
    ports: ["5432:5432"]
    environment:
      POSTGRES_DB: siliconassist
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD: postgres

  docling:                          # PDF text + table extraction sidecar
    image: ds4sd/docling-serve
    ports: ["5001:5001"]
```

Start everything with:

```bash
docker-compose up -d
```

Stop everything with:

```bash
docker-compose down
```

<br />

## ✦ Configuration Reference

| Property | Description | Default |
|---|---|---|
| `spring.ai.ollama.base-url` | Ollama service URL | `http://localhost:11434` |
| `spring.ai.ollama.chat.options.model` | Chat LLM | `mistral` |
| `spring.ai.ollama.embedding.options.model` | Embedding model | `mxbai-embed-large` |
| `spring.ai.vectorstore.pgvector.dimensions` | Embedding dimensions | `1024` |
| `spring.ai.vectorstore.pgvector.index-type` | Vector index type | `HNSW` |
| `app.jwt.access-token-expiry` | Access token TTL (ms) | `900000` |
| `app.jwt.refresh-token-expiry` | Refresh token TTL (ms) | `604800000` |
| `docling.base-url` | Docling sidecar URL | `http://localhost:5001` |
| `app.rag.top-k` | Vector retrieval top-k | `5` |
| `app.rag.final-k` | Chunks after MMR | `2` |
| `app.rag.similarity-threshold` | Cosine threshold | `0.4` |

<br />

## ✦ Performance Characteristics

| Metric | Result |
|---|---|
| Average exact-answer response | 3 – 8 seconds |
| Average RAG-generated response | 15 – 30 seconds |
| Stream timeout limit | 30 seconds |
| PDF upload size limit | 50 MB |
| Max request size | 55 MB |
| Vector retrieval top-k | 5 chunks |
| Final context after MMR | 2 chunks |
| Failed requests (normal load) | 0 |

<br />

## ✦ Running Tests

```bash
# All tests
mvn test

# Specific test class
mvn test -Dtest=QueryServiceTest

# Skip tests (for quick build)
mvn clean install -DskipTests
```

<br />

## ✦ Contributing

```bash
# 1. Fork the repository
# 2. Create your feature branch
git checkout -b feature/your-feature-name

# 3. Make your changes, write tests
# 4. Commit using Conventional Commits
git commit -m "feat: add hybrid keyword + vector retrieval"

# 5. Push and open a Pull Request
git push origin feature/your-feature-name
```

Commit message conventions:

```
feat:     new feature
fix:      bug fix
docs:     documentation changes
refactor: code restructure without behaviour change
test:     adding or updating tests
chore:    build config, dependency updates
```

<br />

## ✦ Related Repositories

| Repo | Description |
|---|---|
| [`siliconassist-frontend`](https://github.com/your-org/siliconassist-frontend) | React frontend — chat UI, admin dashboard |
| [`siliconassist-docs`](https://github.com/your-org/siliconassist-docs) | Architecture docs and API reference |

<br />

## ✦ Team

| Name | Role |
|---|---|
| **Saloni Khandelwal** | Developer — 24MMCD72 |
| **Asish Kumar Morial** | Developer — 24MMCD67 |

*Under the supervision of **Prof. Surajit Das**, Department of Computer Applications, Silicon University, Odisha.*

<br />

## ✦ License

```
MIT License — Copyright (c) 2026 SiliconAssist
```

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files, to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software.

<br />

---

<div align="center">

*Built with care at Silicon University, Bhubaneswar · MCA Batch 2024–26*

<br />

**[ SiliconAssist ]** — *Grounded answers. No hallucinations.*

</div>
