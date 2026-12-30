declare global {
  interface WebTransportHashInit {
    algorithm: string;
    value: BufferSource;
  }

  interface WebTransportOptionsInit {
    allowPooling?: boolean;
    congestionControl?: "default" | "throughput" | "low-latency";
    requireUnreliable?: boolean;
    serverCertificateHashes?: WebTransportHashInit[];
  }

  interface WebTransportCloseInfo {
    closeCode?: number;
    reason?: string;
  }

  interface WebTransportBidirectionalStream {
    readonly readable: ReadableStream<Uint8Array>;
    readonly writable: WritableStream<Uint8Array>;
  }

  interface WebTransportDatagramDuplexStream {
    readonly readable: ReadableStream<Uint8Array>;
    readonly writable: WritableStream<Uint8Array>;
    readonly maxDatagramSize?: number;
  }

  interface WebTransportInstance {
    readonly ready: Promise<void>;
    readonly closed: Promise<WebTransportCloseInfo>;
    readonly datagrams?: WebTransportDatagramDuplexStream;
    readonly incomingUnidirectionalStreams: ReadableStream<ReadableStream<Uint8Array>>;
    readonly incomingBidirectionalStreams: ReadableStream<WebTransportBidirectionalStream>;
    createBidirectionalStream(): Promise<WebTransportBidirectionalStream>;
    createUnidirectionalStream(): Promise<WritableStream<Uint8Array>>;
    close(closeInfo?: WebTransportCloseInfo): void;
  }

  interface WebTransportConstructor {
    new (url: string, options?: WebTransportOptionsInit): WebTransportInstance;
  }

  interface Window {
    WebTransport?: WebTransportConstructor;
  }

  // eslint-disable-next-line no-var
  var WebTransport: WebTransportConstructor | undefined;
}

export {};
