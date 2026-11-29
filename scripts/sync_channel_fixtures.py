#!/usr/bin/env python3
"""Writes app/src/test/resources/sync/transcripts.json from the reference sender.

The phone half of the wallet sync channel (T-174) must put the same bytes on the
wire as the laptop sender that already pushes wallets to real boards:
`tools/syncchannel.py` in the parent monorepo, on Python `noiseprotocol` (MIT).
This script drives that module's own `Session` with fixed keys and a fixed
ephemeral, plays the device with a second `noiseprotocol` connection, and records
every frame and status line. `SyncChannelInteropTest` then replays the file
against the Kotlin `SyncSession` and requires byte equality.

    python3 scripts/sync_channel_fixtures.py <path to the monorepo's tools/>

Needs `pip install noiseprotocol`. Re-run only when the wire changes; the output
is committed so the JVM suite needs no Python.
"""

import base64
import json
import os
import sys

if len(sys.argv) != 2:
    sys.exit(__doc__)
sys.path.insert(0, sys.argv[1])
import syncchannel  # noqa: E402
from noise.connection import Keypair, NoiseConnection  # noqa: E402

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "sync",
                   "transcripts.json")

# Fixed, so the file is reproducible. Not keys anything is paired with.
PHONE_PRIV = bytes(range(1, 33))
DEVICE_PRIV = bytes(range(101, 133))
PHONE_EPH = bytes(range(201, 233))
DEVICE_EPH = bytes((7 * i + 3) & 0xFF for i in range(32))
PSK = bytes((11 * i + 5) & 0xFF for i in range(32))

# A begin frame for a wallet asset, a chunk, and the PAIRED byte.
BEGIN = bytes([0x01, 0x20, 0, 0, 0, 0x78, 0x56, 0x34, 0x12, 18]) + b"wallet/ab/ab12.dat"
CHUNK = bytes([0x02, 0, 0, 0, 0]) + bytes(range(32))
LINES = ["RDY 32", "OK 32 12345678", "OK paired"]


def device_pub():
    probe = NoiseConnection.from_name(b"Noise_IK_25519_AESGCM_SHA256")
    probe.set_keypair_from_private_bytes(Keypair.STATIC, DEVICE_PRIV)
    return probe.noise_protocol.keypairs["s"].public_bytes


def transcript(pairing):
    pub = device_pub()
    phone = syncchannel.Session(PHONE_PRIV, pub, PSK if pairing else None)
    # Session.__init__ already called start_handshake(); noiseprotocol uses a
    # preset ephemeral when one is set before the first write_message().
    phone.n.noise_protocol.handshake_state.e = \
        phone.n.noise_protocol.dh_fn.klass.from_private_bytes(PHONE_EPH)
    hello = phone.hello()

    name = b"Noise_IKpsk2_25519_AESGCM_SHA256" if pairing else b"Noise_IK_25519_AESGCM_SHA256"
    dev = NoiseConnection.from_name(name)
    dev.set_as_responder()
    dev.set_prologue(syncchannel.PROLOGUE)
    if pairing:
        dev.set_psks(PSK)
    dev.set_keypair_from_private_bytes(Keypair.STATIC, DEVICE_PRIV)
    dev.set_keypair_from_private_bytes(Keypair.EPHEMERAL, DEVICE_EPH)
    dev.start_handshake()
    dev.read_message(hello[2:])
    nx2 = "NX2 " + base64.b64encode(dev.write_message()).decode()
    phone.finish(nx2)

    inners = [bytes([syncchannel.INNER_PAIRED])] if pairing else [BEGIN, CHUNK]
    sealed = [phone.seal(i).hex() for i in inners]
    for s in sealed:  # the device must open them in order
        dev.decrypt(bytes.fromhex(s)[1:])
    lines = ["NXS " + base64.b64encode(dev.encrypt(l.encode())).decode() for l in LINES]
    opened = [phone.open_line(l) for l in lines]
    assert opened == LINES, opened
    return {
        "pairing": pairing,
        "phonePrivate": PHONE_PRIV.hex(),
        "phoneEphemeral": PHONE_EPH.hex(),
        "devicePublic": pub.hex(),
        "psk": PSK.hex() if pairing else None,
        "hello": hello.hex(),
        "nx2": nx2,
        "inner": [i.hex() for i in inners],
        "sealed": sealed,
        "statusLines": lines,
        "statusOpened": opened,
    }


def qr():
    pub = device_pub()
    raw = pub + PSK
    b45 = syncchannel.B45
    out = []
    for i in range(0, len(raw), 2):
        if i + 1 < len(raw):
            n = raw[i] * 256 + raw[i + 1]
            out += [b45[n % 45], b45[(n // 45) % 45], b45[n // 2025]]
        else:
            out += [b45[raw[i] % 45], b45[raw[i] // 45]]
    text = syncchannel.QR_PREFIX + "".join(out)
    assert syncchannel.parse_qr(text) == (pub, PSK)
    return {"text": text, "devicePublic": pub.hex(), "psk": PSK.hex()}


def main():
    doc = {
        "source": "tools/syncchannel.py + noiseprotocol, scripts/sync_channel_fixtures.py",
        "qr": qr(),
        "transcripts": [transcript(True), transcript(False)],
    }
    with open(OUT, "w") as f:
        json.dump(doc, f, indent=1)
        f.write("\n")
    print("wrote", os.path.normpath(OUT))


main()
