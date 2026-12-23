export interface QuotaSummary {
  limitBytes: number;
  committedBytes: number;
  reservedBytes: number;
  availableBytes: number;
  updatedAt: string;
}
