"""Exporta XFeat (Apache-2.0, https://github.com/verlab/accelerated_features) a ONNX para Android.

Uso: python3 export_xfeat_onnx.py --xfeat <clon del repo> --out <carpeta assets>

xfeat.onnx    gray[1,1,480,640] float 0..255 -> keypoints[2048,2] px, scores[2048], descriptors[2048,64]
matcher.onnx  a[N,64], b[M,64] -> best_b[N], sim[N], best_a[M]  (vecinos por similitud coseno)
Los puntos con score 0 son relleno y deben descartarse.
"""
import argparse, sys
from pathlib import Path
import torch
import torch.nn.functional as F

H, W, TOP, PRE = 480, 640, 2048, 8192


class Extractor(torch.nn.Module):
    def __init__(self, net):
        super().__init__()
        self.net = net
        net._unfold2d = lambda x, ws=8: F.pixel_unshuffle(x, ws)

    def forward(self, gray):
        feats, logits, reliability = self.net(gray)
        feats = F.normalize(feats, dim=1)
        heat = F.pixel_shuffle(F.softmax(logits, 1)[:, :64], 8)
        peak = F.max_pool2d(heat, 5, stride=1, padding=2)
        heat = torch.where((heat == peak) & (heat > 0.05), heat, torch.zeros_like(heat)).reshape(-1)
        value, index = torch.topk(heat, PRE)
        points = torch.stack([(index % W).float(), torch.div(index, W, rounding_mode="floor").float()], -1)

        def sample(tensor, pts, mode):
            grid = 2.0 * pts / torch.tensor([W - 1.0, H - 1.0]) - 1.0
            return F.grid_sample(tensor, grid[None, :, None], mode=mode, align_corners=False)[0, :, :, 0].t()

        score, order = torch.topk(value * sample(reliability, points, "bilinear")[:, 0], TOP)
        points = points[order]
        return points, score, F.normalize(sample(feats, points, "bicubic"), dim=-1)


class Matcher(torch.nn.Module):
    def forward(self, a, b):
        sim = a @ b.t()
        best = sim.max(1)
        return best.indices, best.values, sim.argmax(0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--xfeat", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    sys.path.insert(0, str(args.xfeat))
    from modules.model import XFeatModel
    net = XFeatModel().eval()
    net.load_state_dict(torch.load(args.xfeat / "weights/xfeat.pt", map_location="cpu"))
    args.out.mkdir(parents=True, exist_ok=True)
    options = dict(opset_version=17, dynamo=False)
    torch.onnx.export(Extractor(net).eval(), torch.rand(1, 1, H, W) * 255, str(args.out / "xfeat.onnx"),
                      input_names=["gray"], output_names=["keypoints", "scores", "descriptors"], **options)
    torch.onnx.export(Matcher(), (torch.rand(5, 64), torch.rand(7, 64)), str(args.out / "matcher.onnx"),
                      input_names=["a", "b"], output_names=["best_b", "sim", "best_a"],
                      dynamic_axes={"a": {0: "n"}, "b": {0: "m"}, "best_b": {0: "n"}, "sim": {0: "n"}, "best_a": {0: "m"}}, **options)
