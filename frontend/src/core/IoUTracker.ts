/**
 * Single shared IoU + centroid temporal tracker with EMA box smoothing.
 * Replaces the 3 copy-pasted trackers from v1 (Night-Vision, Object Detection Pro, Queue Detection).
 */
export interface RawDetection {
  class: string;
  score: number;
  bbox: [number, number, number, number]; // [x, y, width, height]
}

export interface TrackedObject {
  id: number;
  class: string;
  score: number;
  bbox: [number, number, number, number];
  centroid: [number, number];
  groundY: number;
  hits: number;
  misses: number;
  confirmed: boolean;
  isReliable: boolean;
}

export interface TrackerOptions {
  iouThreshold?: number;
  maxMisses?: number;
  minHits?: number;
  emaAlpha?: number;
  minConfidence?: number;
  ambiguousClasses?: ReadonlySet<string>;
}

const DEFAULT_AMBIGUOUS = new Set([
  'cup', 'cell phone', 'remote', 'mouse', 'fork', 'spoon', 'knife', 'toothbrush',
]);

export function computeIoU(a: [number, number, number, number], b: [number, number, number, number]): number {
  const [ax, ay, aw, ah] = a;
  const [bx, by, bw, bh] = b;
  const xL = Math.max(ax, bx);
  const yT = Math.max(ay, by);
  const xR = Math.min(ax + aw, bx + bw);
  const yB = Math.min(ay + ah, by + bh);
  if (xR <= xL || yB <= yT) return 0;
  const inter = (xR - xL) * (yB - yT);
  const union = aw * ah + bw * bh - inter;
  return union > 0 ? inter / union : 0;
}

export class IoUTracker {
  private tracks: TrackedObject[] = [];
  private nextId = 1;
  private readonly iouThreshold: number;
  private readonly maxMisses: number;
  private readonly minHits: number;
  private readonly emaAlpha: number;
  private minConfidence: number;
  private readonly ambiguousClasses: ReadonlySet<string>;

  constructor(options: TrackerOptions = {}) {
    this.iouThreshold = options.iouThreshold ?? 0.30;
    this.maxMisses = options.maxMisses ?? 4;
    this.minHits = options.minHits ?? 2;
    this.emaAlpha = options.emaAlpha ?? 0.65;
    this.minConfidence = options.minConfidence ?? 0.45;
    this.ambiguousClasses = options.ambiguousClasses ?? DEFAULT_AMBIGUOUS;
  }

  setMinConfidence(value: number): void {
    this.minConfidence = Math.max(0.2, Math.min(0.95, value));
  }

  reset(): void {
    this.tracks = [];
    this.nextId = 1;
  }

  update(detections: RawDetection[]): TrackedObject[] {
    const matchedTracks = new Set<number>();
    const matchedDets = new Set<number>();

    for (let dIdx = 0; dIdx < detections.length; dIdx += 1) {
      const det = detections[dIdx];
      const cls = det.class.toLowerCase();
      const isAmb = this.ambiguousClasses.has(cls);
      const threshold = isAmb ? Math.max(this.minConfidence, 0.6) : this.minConfidence;
      if (det.score < threshold * 0.85) continue;

      let bestIoU = 0;
      let bestIdx = -1;
      for (let tIdx = 0; tIdx < this.tracks.length; tIdx += 1) {
        if (matchedTracks.has(tIdx)) continue;
        const iou = computeIoU(det.bbox, this.tracks[tIdx].bbox);
        if (iou > bestIoU) {
          bestIoU = iou;
          bestIdx = tIdx;
        }
      }

      if (bestIoU >= this.iouThreshold && bestIdx !== -1) {
        const track = this.tracks[bestIdx];
        const a = this.emaAlpha;
        track.bbox = [
          a * det.bbox[0] + (1 - a) * track.bbox[0],
          a * det.bbox[1] + (1 - a) * track.bbox[1],
          a * det.bbox[2] + (1 - a) * track.bbox[2],
          a * det.bbox[3] + (1 - a) * track.bbox[3],
        ];
        track.centroid = [track.bbox[0] + track.bbox[2] / 2, track.bbox[1] + track.bbox[3] * 0.9];
        track.groundY = track.bbox[1] + track.bbox[3];
        track.score = a * det.score + (1 - a) * track.score;
        track.class = cls;
        track.hits += 1;
        track.misses = 0;
        const hitsReq = isAmb ? Math.max(this.minHits, 3) : this.minHits;
        const confReq = isAmb ? Math.max(this.minConfidence, 0.62) : this.minConfidence;
        track.confirmed = track.hits >= hitsReq;
        track.isReliable = track.confirmed && track.score >= confReq;
        matchedTracks.add(bestIdx);
        matchedDets.add(dIdx);
      }
    }

    for (let dIdx = 0; dIdx < detections.length; dIdx += 1) {
      if (matchedDets.has(dIdx)) continue;
      const det = detections[dIdx];
      const cls = det.class.toLowerCase();
      const isAmb = this.ambiguousClasses.has(cls);
      const threshold = isAmb ? Math.max(this.minConfidence, 0.6) : this.minConfidence;
      if (det.score < threshold) continue;
      const [x, y, w, h] = det.bbox;
      this.tracks.push({
        id: this.nextId++,
        class: cls,
        score: det.score,
        bbox: [...det.bbox] as [number, number, number, number],
        centroid: [x + w / 2, y + h * 0.9],
        groundY: y + h,
        hits: 1,
        misses: 0,
        confirmed: false,
        isReliable: false,
      });
    }

    for (let tIdx = 0; tIdx < this.tracks.length; tIdx += 1) {
      if (!matchedTracks.has(tIdx)) {
        this.tracks[tIdx].misses += 1;
      }
    }

    this.tracks = this.tracks.filter((t) => t.misses <= this.maxMisses);
    return this.tracks.filter((t) => t.hits >= this.minHits && t.misses === 0);
  }
}
