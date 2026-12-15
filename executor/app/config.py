"""执行器配置，全部可用环境变量覆盖。"""
import os
from pathlib import Path

HOST = os.getenv("GET_EXECUTOR_HOST", "0.0.0.0")
PORT = int(os.getenv("GET_EXECUTOR_PORT", "8690"))

# 后端内部接口（消息通道入站回调用）
BACKEND_URL = os.getenv("GET_BACKEND_URL", "http://127.0.0.1:8680")
INTERNAL_TOKEN = os.getenv("GET_INTERNAL_TOKEN", "get-internal-dev-token")

APP_ROOT = Path(__file__).resolve().parents[1]
DATA_DIR = Path(os.getenv("GET_DATA_DIR", str(APP_ROOT.parent / "data"))).resolve()

# 向量库：以 http(s):// 开头连接独立 Milvus；否则视为 Milvus Lite 的本地文件路径（同一套 MilvusClient 接口）
MILVUS_URI = os.getenv("GET_MILVUS_URI", "") or str(DATA_DIR / "milvus" / "get.db")
MILVUS_TOKEN = os.getenv("GET_MILVUS_TOKEN", "")
MILVUS_COLLECTION = os.getenv("GET_MILVUS_COLLECTION", "get_knowledge")

# 向量模型：bge = 本地 BGE（fastembed / ONNX）；openai = OpenAI 兼容的 embeddings 接口；hash = 仅供离线联调的哈希向量
EMBEDDING_PROVIDER = os.getenv("GET_EMBEDDING_PROVIDER", "bge").lower()
EMBEDDING_MODEL = os.getenv("GET_EMBEDDING_MODEL", "BAAI/bge-small-zh-v1.5")
EMBEDDING_DIM = int(os.getenv("GET_EMBEDDING_DIM", "512"))
EMBEDDING_BASE_URL = os.getenv("GET_EMBEDDING_BASE_URL", "")
EMBEDDING_API_KEY = os.getenv("GET_EMBEDDING_API_KEY", "")
MODEL_DIR = Path(os.getenv("GET_MODEL_DIR", str(DATA_DIR / "models")))

# 内置 SQL MCP Server 只允许把 CSV 导出到这个目录之下
EXPORT_ROOT = Path(os.getenv("GET_EXPORT_ROOT", str(DATA_DIR / "files"))).resolve()

# 发给模型的工具/查询结果截断，避免撑爆上下文
RESULT_CHAR_LIMIT = int(os.getenv("GET_RESULT_CHAR_LIMIT", "6000"))
