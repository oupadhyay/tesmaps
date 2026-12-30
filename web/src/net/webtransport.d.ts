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

  interface WebTransportDatagrams {
    /** Chrome. The standard has replaced it with createWritable. */
    readonly writable?: WritableStream<Uint8Array>;
    createWritable?(): WritableStream<Uint8Array>;
    outgoingMaxAge: number | null;
  }

  interface WebTransportInstance {
    readonly datagrams?: WebTransportDatagrams;
    readonly ready: Promise<void>;
    readonly closed: Promise<WebTransportCloseInfo>;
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
