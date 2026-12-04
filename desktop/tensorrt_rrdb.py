"""Optional local TensorRT engine for the RealESRGAN x2plus RRDB trunk."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import time

import torch
import torch.nn.functional as F
import tensorrt as trt
from spandrel import ModelLoader
from spandrel.__helpers.size_req import pad_tensor, SizeRequirements

SHA256 = "49fafd45f8fd7aa8d31ab2a22d14d91b536c34494a5cfe31eb5d89c2fa266abb"
LOGGER = trt.Logger(trt.Logger.WARNING)


def engine_path(models):
    capability = "".join(str(i) for i in torch.cuda.get_device_capability())
    return Path(models)/f"rrdb-x2-{SHA256[:12]}-sm{capability}-trt{trt.__version__}.engine"


class TensorRTRestorer:
    backend = "tensorrt"
    dtype = torch.float16
    scale = 2

    def __init__(self, path):
        self.runtime = trt.Runtime(LOGGER)
        self.engine = self.runtime.deserialize_cuda_engine(Path(path).read_bytes())
        if self.engine is None:
            raise RuntimeError("TensorRT engine is incompatible with this GPU/runtime")
        self.ctx = self.engine.create_execution_context()
        if self.ctx is None:
            raise RuntimeError("Cannot create TensorRT execution context")
        self.padding = SizeRequirements(minimum=4, multiple_of=4)

    def __call__(self, tensor):
        h,w = tensor.shape[-2:]
        _, padded = pad_tensor(tensor, self.padding)
        # Match the checkpoint's own pixel-unshuffle before its learned trunk.
        data = F.pixel_unshuffle(padded,2).contiguous()
        if not self.ctx.set_input_shape("input",tuple(data.shape)):
            raise ValueError(f"Outside the compiled tile profile: {tuple(data.shape)}")
        out = torch.empty(tuple(self.ctx.get_tensor_shape("output")),device=tensor.device,dtype=self.dtype)
        self.ctx.set_tensor_address("input",data.data_ptr())
        self.ctx.set_tensor_address("output",out.data_ptr())
        stream = torch.cuda.current_stream()
        if not self.ctx.execute_async_v3(stream.cuda_stream):
            raise RuntimeError("TensorRT execution failed")
        data.record_stream(stream)
        return out[:,:,:h*self.scale,:w*self.scale].clamp_(0,1)


def build(models):
    torch.set_num_threads(2)
    torch.manual_seed(95)
    weights = models/"RealESRGAN_x2plus.pth"
    if hashlib.sha256(weights.read_bytes()).hexdigest() != SHA256:
        raise ValueError("Unexpected Real-ESRGAN checkpoint digest")
    reference = ModelLoader().load_from_file(str(weights)).eval().cuda().half()
    assert reference.scale==2 and reference.model.shuffle_factor==2
    dest = engine_path(models)
    with tempfile.TemporaryDirectory(dir=models) as tmp:
        onnx_path = Path(tmp)/"rrdb.onnx"
        sample = torch.rand(1,12,48,48,device="cuda",dtype=torch.float16)
        with torch.inference_mode():
            torch.onnx.export(reference.model.model,sample,onnx_path,input_names=["input"],output_names=["output"],
                dynamic_axes={"input":{2:"height",3:"width"},"output":{2:"out_height",3:"out_width"}},
                opset_version=17,dynamo=False)
        builder = trt.Builder(LOGGER)
        network = builder.create_network(0)
        parser = trt.OnnxParser(network,LOGGER)
        if not parser.parse_from_file(str(onnx_path)):
            raise RuntimeError("\n".join(str(parser.get_error(i)) for i in range(parser.num_errors)))
        config = builder.create_builder_config()
        config.builder_optimization_level=1
        config.set_flag(trt.BuilderFlag.FP16)
        config.set_memory_pool_limit(trt.MemoryPoolType.WORKSPACE, 1 << 30)
        profile = builder.create_optimization_profile()
        profile.set_shape("input",(1,12,2,2),(1,12,96,96),(1,12,120,120))
        config.add_optimization_profile(profile)
        engine = builder.build_serialized_network(network,config)
        if engine is None:
            raise RuntimeError("TensorRT build failed")
        scratch = Path(tmp)/"validated.engine"
        scratch.write_bytes(bytes(engine))
        runner = TensorRTRestorer(scratch)
        report = {"torch":torch.__version__, "tensorrt":trt.__version__,
                  "gpu":torch.cuda.get_device_name(),"weights_sha256":SHA256, "tiles":[]}
        with torch.inference_mode():
            for h,w in ((49,67),(197,240),(240,240)):
                rgb = torch.rand(1,3,h,w,device="cuda",dtype=torch.float16)
                expected = reference(rgb).float()
                actual = runner(rgb).float()
                diff = (actual-expected).abs()
                if not actual.isfinite().all() or diff.mean().item()>.006 or diff.quantile(.999).item()>.04:
                    raise RuntimeError(f"Numerical verification failed on {w}x{h}")
                timing = {}
                for name,model in [("pytorch_ms",reference),("tensorrt_ms",runner)]:
                    model(rgb);torch.cuda.synchronize()
                    start=time.perf_counter()
                    for _ in range(5):model(rgb)
                    torch.cuda.synchronize()
                    timing[name]=round((time.perf_counter()-start)*200,2)
                report["tiles"].append({"height":h,"width":w,"mean_abs_error":diff.mean().item(),**timing})
        print(json.dumps(report,indent=2))
        os.replace(scratch,dest)


if __name__=="__main__":
    build(Path(__file__).parent/"models")
