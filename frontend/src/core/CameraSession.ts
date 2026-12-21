/**
 * Singleton always-alive camera stream manager with generation guards
 * and automatic reconnect watchdog (ported from SmartNav v1 camera-session.js).
 */
export type CameraErrorCode = 'permission-denied' | 'timeout' | 'pending' | 'unavailable' | 'cancelled' | 'startup-failed';

export class CameraStartupError extends Error {
  readonly code: CameraErrorCode;
  constructor(code: CameraErrorCode, message: string, cause?: unknown) {
    super(message);
    this.name = 'CameraStartupError';
    this.code = code;
    if (cause !== undefined) {
      (this as { cause?: unknown }).cause = cause;
    }
  }
}

type StreamListener = (stream: MediaStream | null, error?: CameraStartupError) => void;

export class CameraSession {
  private static instance: CameraSession | null = null;
  private stream: MediaStream | null = null;
  private pendingRequest: Promise<MediaStream> | null = null;
  private generation = 0;
  private refCount = 0;
  private watchdogTimer: number | null = null;
  private listeners = new Set<StreamListener>();
  private readonly timeoutMs = 15000;

  static getInstance(): CameraSession {
    if (!CameraSession.instance) {
      CameraSession.instance = new CameraSession();
    }
    return CameraSession.instance;
  }

  get currentStream(): MediaStream | null {
    return this.stream;
  }

  get isPending(): boolean {
    return this.pendingRequest !== null;
  }

  subscribe(listener: StreamListener): () => void {
    this.listeners.add(listener);
    if (this.stream) listener(this.stream);
    return () => {
      this.listeners.delete(listener);
    };
  }

  async acquire(constraints?: MediaStreamConstraints): Promise<MediaStream> {
    this.refCount += 1;
    if (this.isStreamAlive(this.stream)) {
      return this.stream!;
    }
    if (this.pendingRequest) {
      return this.pendingRequest;
    }
    return this.startInternal(constraints);
  }

  release(): void {
    this.refCount = Math.max(0, this.refCount - 1);
    if (this.refCount === 0) {
      this.stopWatchdog();
      // Keep stream warm briefly across rapid route transitions; stop if still unused after 4s
      window.setTimeout(() => {
        if (this.refCount === 0) {
          this.stop();
        }
      }, 4000);
    }
  }

  async captureJpegBlob(video: HTMLVideoElement, maxDim = 640, quality = 0.72): Promise<Blob> {
    if (video.readyState < 2 || !video.videoWidth || !video.videoHeight) {
      throw new Error('Camera frame is not ready.');
    }
    let w = video.videoWidth;
    let h = video.videoHeight;
    if (w > maxDim || h > maxDim) {
      const ratio = maxDim / Math.max(w, h);
      w = Math.max(1, Math.round(w * ratio));
      h = Math.max(1, Math.round(h * ratio));
    }
    const canvas = typeof OffscreenCanvas !== 'undefined'
      ? new OffscreenCanvas(w, h)
      : Object.assign(document.createElement('canvas'), { width: w, height: h });
    const ctx = canvas.getContext('2d');
    if (!ctx) throw new Error('Canvas 2D context unavailable.');
    (ctx as CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D).drawImage(video, 0, 0, w, h);

    if ('convertToBlob' in canvas) {
      return canvas.convertToBlob({ type: 'image/jpeg', quality });
    }
    return new Promise<Blob>((resolve, reject) => {
      (canvas as HTMLCanvasElement).toBlob(
        (blob) => (blob ? resolve(blob) : reject(new Error('Failed to encode JPEG frame.'))),
        'image/jpeg',
        quality,
      );
    });
  }

  stop(): void {
    this.generation += 1;
    this.stopWatchdog();
    if (this.stream) {
      this.stream.getTracks().forEach((t) => t.stop());
      this.stream = null;
    }
    this.emit(null);
  }

  private async startInternal(constraints?: MediaStreamConstraints): Promise<MediaStream> {
    if (!navigator.mediaDevices || typeof navigator.mediaDevices.getUserMedia !== 'function') {
      const err = new CameraStartupError('unavailable', 'Camera access is unavailable in this browser.');
      this.emit(null, err);
      throw err;
    }

    const gen = ++this.generation;
    const targetConstraints: MediaStreamConstraints = constraints ?? {
      video: { width: { ideal: 1280 }, height: { ideal: 720 }, facingMode: { ideal: 'environment' } },
      audio: false,
    };

    const request = navigator.mediaDevices
      .getUserMedia(targetConstraints)
      .catch((primaryErr) => {
        if (primaryErr?.name === 'NotAllowedError' || primaryErr?.name === 'SecurityError') {
          throw primaryErr;
        }
        return navigator.mediaDevices.getUserMedia({ video: true, audio: false });
      });

    this.pendingRequest = request;

    let timer: number | undefined;
    const timeout = new Promise<never>((_, reject) => {
      timer = window.setTimeout(() => {
        reject(new CameraStartupError('timeout', 'Camera permission request timed out.'));
      }, this.timeoutMs);
    });

    try {
      const stream = await Promise.race([request, timeout]);
      if (gen !== this.generation) {
        stream.getTracks().forEach((t) => t.stop());
        throw new CameraStartupError('cancelled', 'Camera startup cancelled.');
      }
      this.stream = stream;
      this.bindTrackWatchers(stream);
      this.startWatchdog();
      this.emit(stream);
      return stream;
    } catch (err) {
      const normalized = this.normalizeError(err);
      if (normalized.code === 'timeout' && gen === this.generation) {
        this.generation += 1;
      }
      this.emit(null, normalized);
      throw normalized;
    } finally {
      if (timer !== undefined) window.clearTimeout(timer);
      if (this.pendingRequest === request) this.pendingRequest = null;
    }
  }

  private bindTrackWatchers(stream: MediaStream): void {
    stream.getVideoTracks().forEach((track) => {
      track.addEventListener('ended', () => {
        if (this.refCount > 0 && this.stream === stream) {
          this.stream = null;
          void this.startInternal().catch(() => {});
        }
      });
    });
  }

  private startWatchdog(): void {
    this.stopWatchdog();
    this.watchdogTimer = window.setInterval(() => {
      if (this.refCount > 0 && !this.isStreamAlive(this.stream) && !this.pendingRequest) {
        void this.startInternal().catch(() => {});
      }
    }, 5000);
  }

  private stopWatchdog(): void {
    if (this.watchdogTimer !== null) {
      window.clearInterval(this.watchdogTimer);
      this.watchdogTimer = null;
    }
  }

  private isStreamAlive(stream: MediaStream | null): boolean {
    if (!stream || !stream.active) return false;
    return stream.getVideoTracks().some((t) => t.readyState === 'live');
  }

  private emit(stream: MediaStream | null, error?: CameraStartupError): void {
    this.listeners.forEach((fn) => fn(stream, error));
  }

  private normalizeError(err: unknown): CameraStartupError {
    if (err instanceof CameraStartupError) return err;
    const name = (err as { name?: string })?.name;
    if (name === 'NotAllowedError' || name === 'SecurityError') {
      return new CameraStartupError('permission-denied', 'Camera permission denied.', err);
    }
    if (name === 'NotFoundError' || name === 'NotReadableError' || name === 'OverconstrainedError') {
      return new CameraStartupError('unavailable', 'No usable camera device found.', err);
    }
    return new CameraStartupError('startup-failed', 'Unable to start camera.', err);
  }
}
