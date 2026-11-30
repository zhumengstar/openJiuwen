// =============================================================================
// DeepAnalyze - Retriever System
// =============================================================================
// Owns the lightweight retrieval initialization pipeline used by knowledge and
// search routes. Importing this module must not pull in the local Agent
// Orchestrator, ToolRegistry, AgentRunner, plugin runtime, or MCP client.
// =============================================================================

import type { Retriever } from "../../wiki/retriever.js";
import { logInfo } from "../../utils/logger.js";

export interface RetrieverSystem {
  retriever: Retriever;
  modelRouter: import("../../models/router.js").ModelRouter;
  embeddingManager: import("../../models/embedding.js").EmbeddingManager;
  indexer: import("../../wiki/indexer.js").Indexer;
  linker: import("../../wiki/linker.js").Linker;
}

let retrieverSystemInstance: RetrieverSystem | null = null;
let retrieverSystemInitPromise: Promise<RetrieverSystem> | null = null;

export async function getRetrieverSystem(): Promise<RetrieverSystem> {
  if (retrieverSystemInstance) {
    return retrieverSystemInstance;
  }
  if (retrieverSystemInitPromise) {
    return retrieverSystemInitPromise;
  }

  retrieverSystemInitPromise = initializeRetrieverSystem();
  try {
    retrieverSystemInstance = await retrieverSystemInitPromise;
    return retrieverSystemInstance;
  } catch (err) {
    retrieverSystemInitPromise = null;
    throw err;
  }
}

export async function getRetriever(): Promise<Retriever> {
  const { retriever } = await getRetrieverSystem();
  return retriever;
}

export function resetRetrieverSystem(): void {
  retrieverSystemInstance = null;
  retrieverSystemInitPromise = null;
}

async function initializeRetrieverSystem(): Promise<RetrieverSystem> {
  const { ModelRouter } = await import("../../models/router.js");
  const { EmbeddingManager } = await import("../../models/embedding.js");
  const { Indexer } = await import("../../wiki/indexer.js");
  const { Linker } = await import("../../wiki/linker.js");
  const { Retriever } = await import("../../wiki/retriever.js");

  logInfo("[RetrieverSystem] Initializing retrieval pipeline...");

  const modelRouter = new ModelRouter();
  await modelRouter.initialize();

  const embeddingManager = new EmbeddingManager(modelRouter);
  await embeddingManager.initialize();

  const linker = new Linker();
  const indexer = new Indexer(embeddingManager);
  const retriever = new Retriever(indexer, linker, embeddingManager);

  logInfo("[RetrieverSystem] Retrieval pipeline initialized.");
  return { retriever, modelRouter, embeddingManager, indexer, linker };
}
