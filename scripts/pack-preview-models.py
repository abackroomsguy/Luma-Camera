#!/usr/bin/env python3
"""Pack two pinned TensorFlow GraphDefs as little-endian GLES convolution weights."""
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
import struct
from urllib.request import urlopen

OUTPUT = Path(__file__).resolve().parents[1] / "android/app/src/main/assets/preview"
MODELS = {
    # Git commit, path, SHA256, convolution depth, PReLU vs final tanh.
    "fsrcnn": ("Saafke/FSRCNN_Tensorflow/6a4812c4ef1c4f5947d79beafa32a05a6eb4a94d",
               "models/FSRCNN-small_x2.pb", "429e4793d049c1ae16ddbbc322fd11c3c08831c0c20137390b4d098976a2b0d9", 5),
    "espcn": ("fannymonori/TF-ESPCN/5c628eca82028161a53e1265cc3a5b571ab8625f",
              "export/ESPCN_x2.pb", "59f77351e1d7c0057bf6fe088b4a8a07e42c468c8c8aebb674a6b4ea1823221d", 3),
}


def fields(data):
    def varint(pos):
        number = shift = 0
        while data[pos] & 128:
            number |= (data[pos] & 127) << shift
            shift += 7
            pos += 1
        return number | (data[pos] << shift), pos + 1

    result = defaultdict(list)
    pos = 0
    while pos < len(data):
        key, pos = varint(pos)
        field, wire = divmod(key, 8)
        if wire == 0:
            value, pos = varint(pos)
        else:
            if wire == 2:
                count, pos = varint(pos)
            else:
                count = {1: 8, 5: 4}[wire]
            value = data[pos:pos + count]
            pos += count
        result[field].append(value)
    return result


def pack(data, depth, fsrcnn):
    tensors = {}
    for node in map(fields, fields(data)[1]):
        if node[2][0] != b"Const":
            continue
        name = node[1][0].decode()
        for attr in map(fields, node[5]):
            if attr[1][0] == b"value":
                tensor = fields(fields(attr[2][0])[8][0])
                if tensor[1][0] == 1:  # DT_FLOAT
                    dims = [fields(dim)[1][0] for dim in fields(tensor[2][0])[2]]
                    raw = tensor[4][0] if tensor[4] else b"".join(tensor[5])
                    tensors[name] = (dims, struct.unpack(f"<{len(raw)//4}f", raw))
    result = bytearray(struct.pack("<I", depth))
    for layer in range(1, depth + 1):
        (k, kw, n_in, n_out), weights = tensors[f"f{layer}"]
        assert k == kw and k % 2
        bias = tensors[f"b{layer}"][1]
        alpha = tensors.get(f"alpha{layer}", ([], [0.0]*n_out))[1]
        activation = 1 if layer < depth else (0 if fsrcnn else 2)
        result.extend(struct.pack("<4I", k, n_in, n_out, activation))
        in_packs, out_packs = (n_in + 3)//4, (n_out + 3)//4
        for group in range(out_packs):
            for values in (bias, alpha):
                for out in range(group*4, group*4+4):
                    result.extend(struct.pack("<f", values[min(len(values)-1,out)] if out < n_out else 0))
            for tap in range(k*k):
                for part in range(in_packs):
                    for out in range(group*4, group*4+4):
                        for inp in range(part*4, part*4+4):
                            value = weights[(tap*n_in+inp)*n_out+out] if out < n_out and inp < n_in else 0
                            result.extend(struct.pack("<f", value))
    return result


if __name__ == "__main__":
    OUTPUT.mkdir(parents=True, exist_ok=True)
    for name, (origin, path, digest, layers) in MODELS.items():
        with urlopen(f"https://raw.githubusercontent.com/{origin}/{path}", timeout=30) as source:
            data = source.read()
        if sha256(data).hexdigest() != digest:
            raise ValueError(f"{name} checkpoint checksum mismatch")
        (OUTPUT / f"{name}.bin").write_bytes(pack(data, layers, name == "fsrcnn"))
