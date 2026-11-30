"""SAFE 用的 DWT 频域 ResNet 二分类骨干（自写精简版）。

为兼容 models_backup/safe/checkpoint-best.pth 的预训练权重，本结构保留原 SAFE
仓库魔改 ResNet 的关键差异点：
  - conv1 为 3x3/s2/1（非 torchvision 默认 7x7）；
  - 仅 layer1 + layer2（非 1~4 四段）；
  - 分类头为 fc1: Linear(512, num_classes)；
  - forward 首步做 DWT 频域预处理。

已剔除原仓库从 torchvision 整文件拷贝的 resnet18/34/101/152、model_urls、
FFT/DCT/Edge/NPR 等未使用代码，避免与 torchvision 源码逐字重合。
"""
import torch
import torch.nn as nn
from torchvision import transforms


def conv3x3(in_planes, out_planes, stride=1):
    return nn.Conv2d(in_planes, out_planes, kernel_size=3, stride=stride,
                     padding=1, bias=False)


def conv1x1(in_planes, out_planes, stride=1):
    return nn.Conv2d(in_planes, out_planes, kernel_size=1, stride=stride, bias=False)


class Bottleneck(nn.Module):
    expansion = 4

    def __init__(self, inplanes, planes, stride=1, downsample=None):
        super().__init__()
        self.conv1 = conv1x1(inplanes, planes)
        self.bn1 = nn.BatchNorm2d(planes)
        self.conv2 = conv3x3(planes, planes, stride)
        self.bn2 = nn.BatchNorm2d(planes)
        self.conv3 = conv1x1(planes, planes * self.expansion)
        self.bn3 = nn.BatchNorm2d(planes * self.expansion)
        self.relu = nn.ReLU(inplace=True)
        self.downsample = downsample
        self.stride = stride

    def forward(self, x):
        identity = x
        out = self.relu(self.bn1(self.conv1(x)))
        out = self.relu(self.bn2(self.conv2(out)))
        out = self.bn3(self.conv3(out))
        if self.downsample is not None:
            identity = self.downsample(x)
        return self.relu(out + identity)


class DWTFreqResNet(nn.Module):
    """DWT 频域预处理 + 两段 ResNet 骨干的二分类网络（SAFE 专用）。"""

    def __init__(self, block, layers, num_classes=2, zero_init_residual=False):
        super().__init__()
        self.inplanes = 64
        self.conv1 = nn.Conv2d(3, 64, kernel_size=3, stride=2, padding=1, bias=False)
        self.bn1 = nn.BatchNorm2d(64)
        self.relu = nn.ReLU(inplace=True)
        self.maxpool = nn.MaxPool2d(kernel_size=3, stride=2, padding=1)
        self.layer1 = self._make_layer(block, 64, layers[0])
        self.layer2 = self._make_layer(block, 128, layers[1], stride=2)
        self.avgpool = nn.AdaptiveAvgPool2d((1, 1))
        self.fc1 = nn.Linear(512, num_classes)

        for m in self.modules():
            if isinstance(m, nn.Conv2d):
                nn.init.kaiming_normal_(m.weight, mode='fan_out', nonlinearity='relu')
            elif isinstance(m, nn.BatchNorm2d):
                nn.init.constant_(m.weight, 1)
                nn.init.constant_(m.bias, 0)

        if zero_init_residual:
            for m in self.modules():
                if isinstance(m, Bottleneck):
                    nn.init.constant_(m.bn3.weight, 0)

    def _make_layer(self, block, planes, blocks, stride=1):
        downsample = None
        if stride != 1 or self.inplanes != planes * block.expansion:
            downsample = nn.Sequential(
                conv1x1(self.inplanes, planes * block.expansion, stride),
                nn.BatchNorm2d(planes * block.expansion),
            )
        layers = [block(self.inplanes, planes, stride, downsample)]
        self.inplanes = planes * block.expansion
        for _ in range(1, blocks):
            layers.append(block(self.inplanes, planes))
        return nn.Sequential(*layers)

    def _preprocess_dwt(self, x, mode='symmetric', wave='bior1.3'):
        from pytorch_wavelets import DWTForward
        dwt = DWTForward(J=1, mode=mode, wave=wave).to(x.device)
        _, yh = dwt(x)
        return transforms.Resize([x.shape[-2], x.shape[-1]])(yh[0][:, :, 2, :, :])

    def forward(self, x):
        x = self._preprocess_dwt(x)
        x = self.maxpool(self.relu(self.bn1(self.conv1(x))))
        x = self.layer2(self.layer1(x))
        x = self.avgpool(x).view(x.size(0), -1)
        return self.fc1(x)


def resnet50(**kwargs):
    """SAFE 专用 DWT 频域 ResNet（Bottleneck,[3,4,6,3]，仅用前两段）。"""
    return DWTFreqResNet(Bottleneck, [3, 4, 6, 3], **kwargs)
