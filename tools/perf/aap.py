"""
The Android Auto Protocol, as little of it as two test tools need: fake-aa.py (the phone's side) and aa-window.py (the
car's side). It is written apart from the app's Kotlin on purpose, so that a mistake in one shows against the other.

Frame: channel u8, flags u8, length u16, total length u32 on a first fragment only, body. Message: id u16, payload.
After the handshake each body is one or more TLS records.
"""
import socket
import ssl
import struct
import threading

VERSION_REQUEST, VERSION_RESPONSE, SSL_DATA, AUTH_COMPLETE = 1, 2, 3, 4
DISCOVERY_REQUEST, DISCOVERY_RESPONSE, OPEN_REQUEST, OPEN_RESPONSE = 5, 6, 7, 8
PING_REQUEST, PING_RESPONSE, NAV_FOCUS_REQUEST, NAV_FOCUS = 11, 12, 13, 14
BYE_REQUEST, BYE_RESPONSE, AUDIO_FOCUS_REQUEST, AUDIO_FOCUS = 15, 16, 18, 19
MEDIA_DATA, CODEC_CONFIG = 0, 1
MEDIA_SETUP, MEDIA_START, MEDIA_STOP, MEDIA_CONFIG, MEDIA_ACK = 0x8000, 0x8001, 0x8002, 0x8003, 0x8004
MICROPHONE_REQUEST, MICROPHONE_RESPONSE, VIDEO_FOCUS_REQUEST, VIDEO_FOCUS = 0x8005, 0x8006, 0x8007, 0x8008
SENSOR_REQUEST, SENSOR_RESPONSE, SENSOR_BATCH = 0x8001, 0x8002, 0x8003
INPUT_REPORT, KEY_BINDING_REQUEST, KEY_BINDING_RESPONSE = 0x8001, 0x8002, 0x8003
CONTROL, SENSOR, VIDEO, INPUT, SYSTEM_AUDIO, MICROPHONE = 0, 1, 2, 3, 5, 7
FIRST, LAST, CONTROL_FLAG, ENCRYPTED = 1, 2, 4, 8
FRAGMENT = 0x4000


def varint(value):
    value &= (1 << 64) - 1
    out = bytearray()
    while value > 0x7F:
        out.append(value & 0x7F | 0x80)
        value >>= 7
    return bytes(out + bytes([value]))


def proto(*fields):
    """Fields are (number, int | str | bytes); bytes are a message built with this same function."""
    out = b""
    for number, value in fields:
        if isinstance(value, int):
            out += varint(number << 3) + varint(value)
        else:
            data = value.encode() if isinstance(value, str) else value
            out += varint(number << 3 | 2) + varint(len(data)) + data
    return out


def parse(data):
    """{number: [values]}, with nested messages as bytes."""
    fields, at = {}, 0

    def number():
        nonlocal at
        value = shift = 0
        while True:
            byte = data[at]
            at += 1
            value |= (byte & 0x7F) << shift
            shift += 7
            if byte < 0x80:
                return value

    while at < len(data):
        key = number()
        kind = key & 7
        if kind == 0:
            value = number()
        else:
            size = {1: 8, 5: 4}.get(kind) or number()
            value = data[at:at + size]
            at += size
        fields.setdefault(key >> 3, []).append(value)
    return fields


class Link:
    """One thread may read while others send."""

    def __init__(self, sock: socket.socket, context: ssl.SSLContext, server_side: bool):
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock = sock
        self.reader = sock.makefile("rb", 1 << 18)
        self.incoming, self.outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
        self.tls = context.wrap_bio(self.incoming, self.outgoing, server_side=server_side)
        self.lock = threading.Lock()
        self.partial = {}

    def send_plain(self, id, body=b""):
        data = struct.pack(">H", id) + body
        self.sock.sendall(struct.pack(">BBH", CONTROL, FIRST | LAST, len(data)) + data)

    def send(self, channel, id, body=b"", control=False):
        message = struct.pack(">H", id) + body
        out = b""
        with self.lock:
            for at in range(0, len(message), FRAGMENT):
                end = min(at + FRAGMENT, len(message))
                flags = ENCRYPTED | (FIRST if at == 0 else 0) | (LAST if end == len(message) else 0) | (CONTROL_FLAG if control else 0)
                self.tls.write(message[at:end])
                data = self.outgoing.read()
                total = struct.pack(">I", len(message)) if flags & (FIRST | LAST) == FIRST else b""
                out += struct.pack(">BBH", channel, flags, len(data)) + total + data
            self.sock.sendall(out)

    def receive(self):
        """Returns (channel, id, payload). Raises EOFError when the other side is gone."""
        while True:
            head = self._read(4)
            channel, flags, length = struct.unpack(">BBH", head)
            if flags & (FIRST | LAST) == FIRST:
                self._read(4)
            data = self._read(length)
            if flags & ENCRYPTED:
                data = self._decrypt(data)
            if flags & FIRST:
                self.partial[channel] = bytearray()
            self.partial[channel] += data
            if flags & LAST:
                message = bytes(self.partial.pop(channel))
                return channel, struct.unpack(">H", message[:2])[0], message[2:]

    def _read(self, size):
        data = self.reader.read(size)
        if data is None or len(data) < size:
            raise EOFError("the other side closed the connection")
        return data

    def _decrypt(self, data):
        out = b""
        with self.lock:
            self.incoming.write(data)
            while True:
                try:
                    out += self.tls.read(1 << 16)
                except ssl.SSLWantReadError:
                    return out

    def handshake(self):
        while True:
            try:
                self.tls.do_handshake()
                done = True
            except ssl.SSLWantReadError:
                done = False
            data = self.outgoing.read()
            if data:
                self.send_plain(SSL_DATA, data)
            if done:
                return
            _, id, body = self.receive()
            if id != SSL_DATA:
                raise OSError(f"expected TLS data, got message {id}")
            self.incoming.write(body)

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()


def context(server_side, cert, key):
    result = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER if server_side else ssl.PROTOCOL_TLS_CLIENT)
    result.check_hostname = False
    result.verify_mode = ssl.CERT_NONE  # The other side is this machine or the phone on the cable.
    result.maximum_version = ssl.TLSVersion.TLSv1_2
    result.set_ciphers("DEFAULT:@SECLEVEL=0")  # The published head unit certificate is from 2014.
    result.load_cert_chain(cert, key)
    return result
