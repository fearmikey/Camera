"""LPIPS (AlexNet, v0.1) for quality.py, without torchvision (whose wheels often lag torch).

Same layers and weights as the lpips package (BSD-2-Clause): pip install torch lpips (the
package supplies the linear-layer weights; it is not imported). The AlexNet weights are
torchvision's, downloaded once from download.pytorch.org into build/.
"""
import importlib.util
import os
import urllib.request

import torch
import torch.nn as nn

ALEX_URL = 'https://download.pytorch.org/models/alexnet-owt-7be5be79.pth'
HERE = os.path.dirname(os.path.abspath(__file__))


class Lpips(nn.Module):
    def __init__(self):
        super().__init__()
        spec = importlib.util.find_spec('lpips')
        if spec is None:
            raise RuntimeError('pip install lpips (for its weights)')
        lin_path = os.path.join(os.path.dirname(spec.origin), 'weights', 'v0.1', 'alex.pth')
        alex_path = os.path.join(HERE, 'build', 'alexnet-owt-7be5be79.pth')
        if not os.path.exists(alex_path):
            os.makedirs(os.path.dirname(alex_path), exist_ok=True)
            urllib.request.urlretrieve(ALEX_URL, alex_path)
        f = nn.Sequential(
            nn.Conv2d(3, 64, 11, 4, 2), nn.ReLU(True), nn.MaxPool2d(3, 2),
            nn.Conv2d(64, 192, 5, padding=2), nn.ReLU(True), nn.MaxPool2d(3, 2),
            nn.Conv2d(192, 384, 3, padding=1), nn.ReLU(True),
            nn.Conv2d(384, 256, 3, padding=1), nn.ReLU(True),
            nn.Conv2d(256, 256, 3, padding=1), nn.ReLU(True))
        state = torch.load(alex_path, map_location='cpu', weights_only=True)
        f.load_state_dict({k[len('features.'):]: v for k, v in state.items() if k.startswith('features.')})
        self.f = f.eval()
        self.taps = [1, 4, 7, 9, 11]
        lin = torch.load(lin_path, map_location='cpu', weights_only=True)
        self.lins = [lin['lin%d.model.1.weight' % i] for i in range(5)]
        self.shift = torch.tensor([-.030, -.088, -.188]).view(1, 3, 1, 1)
        self.scale = torch.tensor([.458, .448, .450]).view(1, 3, 1, 1)

    def feats(self, x):
        x = (x - self.shift) / self.scale
        out = []
        for i, layer in enumerate(self.f):
            x = layer(x)
            if i in self.taps:
                out.append(x)
        return out

    @torch.no_grad()
    def forward(self, a, b):
        """a, b: HxWx3 uint8 arrays. Lower = more alike."""
        ta = torch.from_numpy(a.copy()).permute(2, 0, 1)[None].float() / 127.5 - 1
        tb = torch.from_numpy(b.copy()).permute(2, 0, 1)[None].float() / 127.5 - 1
        total = 0
        for fa, fb, w in zip(self.feats(ta), self.feats(tb), self.lins):
            na = fa / (fa.pow(2).sum(1, keepdim=True).sqrt() + 1e-10)
            nb = fb / (fb.pow(2).sum(1, keepdim=True).sqrt() + 1e-10)
            total = total + ((na - nb) ** 2 * w).sum(1).mean()
        return float(total)
