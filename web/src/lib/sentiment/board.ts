export type SentimentRow = {
  symbol: string;
  longPct: number;
  shortPct: number;
  longVolume: number | null;
  shortVolume: number | null;
  longPositions: number | null;
  shortPositions: number | null;
  collectedAt: string;
};

export type SentimentChange = {
  id: string;
  symbol: string;
  previousLong: number;
  currentLong: number;
  previousShort: number;
  currentShort: number;
  longChange: number;
  shortChange: number;
  detectedAt: string;
  candleTime: string;
  observedAt: null;
  timeframe: "M1";
};

export type SentimentStatus = {
  status: "live" | "stale" | "error" | "idle";
  message: string;
  lastSuccessAt: string | null;
  lastAttemptAt: string | null;
  symbolCount: number;
  source: string;
  ageSec: number | null;
};

export type SentimentPoint = {
  symbol: string;
  longPct: number;
  shortPct: number;
  collectedAt: string;
};

export type SentimentBoard = {
  status: SentimentStatus;
  rows: SentimentRow[];
  events: SentimentChange[];
  points: SentimentPoint[];
  log: string[];
};
