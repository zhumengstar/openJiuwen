# -*- coding: utf-8 -*-
"""
MVSS-Net 篡改检测模型网络结构
"""

from dataclasses import dataclass, field
from typing import List, Tuple, Optional, Dict

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F


@dataclass
class TamperingRegion:
    bbox: Tuple[int, int, int, int]
    confidence: float
    area_ratio: float
    type: str = "unknown"


@dataclass
class TamperingResult:
    is_tampered: bool
    confidence: float
    mask: np.ndarray = None
    tampered_regions: List[TamperingRegion] = field(default_factory=list)
    tampered_area_ratio: float = 0.0
    inference_time: float = 0.0
    error: Optional[str] = None
    
    def to_dict(self) -> Dict:
        return {
            "is_tampered": self.is_tampered,
            "confidence": self.confidence,
            "tampered_area_ratio": self.tampered_area_ratio,
            "tampered_regions": [
                {"bbox": r.bbox, "confidence": r.confidence, "area_ratio": r.area_ratio, "type": r.type}
                for r in self.tampered_regions
            ],
            "inference_time": self.inference_time,
            "error": self.error
        }


class PositionAttentionModule(nn.Module):
    def __init__(self, in_channels=1024, inter_channels=128):
        super().__init__()
        self.conv_b = nn.Conv2d(in_channels, inter_channels, 1, bias=True)
        self.conv_c = nn.Conv2d(in_channels, inter_channels, 1, bias=True)
        self.conv_d = nn.Conv2d(in_channels, in_channels, 1, bias=True)
        self.alpha = nn.Parameter(torch.zeros(1))
        
    def forward(self, x):
        batch, channels, height, width = x.shape
        b = self.conv_b(x).view(batch, -1, height * width)
        c = self.conv_c(x).view(batch, -1, height * width)
        d = self.conv_d(x).view(batch, -1, height * width)
        attn = torch.bmm(b.permute(0, 2, 1), c)
        attn = F.softmax(attn, dim=-1)
        out = torch.bmm(d, attn.permute(0, 2, 1))
        out = out.view(batch, -1, height, width)
        return self.alpha * out + x


class ChannelAttentionModule(nn.Module):
    def __init__(self):
        super().__init__()
        self.beta = nn.Parameter(torch.zeros(1))
        
    def forward(self, x):
        batch, channels, height, width = x.shape
        a = x.view(batch, channels, height * width)
        b = x.view(batch, channels, height * width)
        attn = torch.bmm(a.permute(0, 2, 1), b)
        attn = F.softmax(attn, dim=-1)
        c = x.view(batch, channels, height * width)
        out = torch.bmm(c, attn)
        out = out.view(batch, channels, height, width)
        return self.beta * out + x


class ERB(nn.Module):
    def __init__(self, in_channels):
        super().__init__()
        self.conv1 = nn.Conv2d(in_channels, 1, 1, bias=True)
        self.conv2 = nn.Conv2d(1, 1, 3, padding=1, bias=True)
        self.bn = nn.BatchNorm2d(1)
        self.conv3 = nn.Conv2d(1, 1, 3, padding=1, bias=True)
        
    def forward(self, x):
        x = self.conv1(x)
        x = self.conv2(x)
        x = self.bn(x)
        x = self.conv3(x)
        return x


class ConstrainConv(nn.Module):
    def __init__(self, in_channels=3, kernel_size=24):
        super().__init__()
        self.kernel = nn.Parameter(torch.randn(1, in_channels, kernel_size))
        
    def forward(self, x):
        batch, channels, height, width = x.shape
        kernel = self.kernel.repeat(channels, 1, 1)
        return F.conv2d(x, kernel.unsqueeze(1), groups=channels, padding='same')


class MVSSNet(nn.Module):
    def __init__(self, pretrained=True):
        super().__init__()
        from torchvision.models import resnet50, ResNet50_Weights
        rgb_backbone = resnet50(weights=ResNet50_Weights.IMAGENET1K_V1 if pretrained else None)
        self.model = nn.ModuleDict({
            'conv1': rgb_backbone.conv1,
            'bn1': rgb_backbone.bn1,
            'layer1': rgb_backbone.layer1,
            'layer2': rgb_backbone.layer2,
            'layer3': rgb_backbone.layer3,
            'layer4': rgb_backbone.layer4,
            'fc': rgb_backbone.fc
        })
        self.relu = rgb_backbone.relu
        self.maxpool = rgb_backbone.maxpool
        
        noise_backbone = resnet50(weights=None)
        self.noise_extractor = nn.ModuleDict({
            'model': nn.ModuleDict({
                'conv1': noise_backbone.conv1,
                'bn1': noise_backbone.bn1,
                'layer1': noise_backbone.layer1,
                'layer2': noise_backbone.layer2,
                'layer3': noise_backbone.layer3,
                'layer4': noise_backbone.layer4,
                'fc': noise_backbone.fc
            })
        })
        
        self.constrain_conv = ConstrainConv(3, 24)
        self.sobel_x1 = nn.Sequential(nn.Conv2d(256, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_y1 = nn.Sequential(nn.Conv2d(256, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_x2 = nn.Sequential(nn.Conv2d(512, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_y2 = nn.Sequential(nn.Conv2d(512, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_x3 = nn.Sequential(nn.Conv2d(1024, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_y3 = nn.Sequential(nn.Conv2d(1024, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_x4 = nn.Sequential(nn.Conv2d(2048, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        self.sobel_y4 = nn.Sequential(nn.Conv2d(2048, 1, 3, padding=1, bias=False), nn.BatchNorm2d(1))
        
        self.erb_db_1 = ERB(256)
        self.erb_db_2 = ERB(512)
        self.erb_db_3 = ERB(1024)
        self.erb_db_4 = ERB(2048)
        self.erb_trans_1 = ERB(1)
        self.erb_trans_2 = ERB(1)
        self.erb_trans_3 = ERB(1)
        
        self.head = nn.ModuleDict({
            'conv_p1': nn.Sequential(nn.Conv2d(4096, 1024, 3, padding=1, bias=False), nn.BatchNorm2d(1024)),
            'conv_c1': nn.Sequential(nn.Conv2d(4096, 1024, 3, padding=1, bias=False), nn.BatchNorm2d(1024)),
            'pam': PositionAttentionModule(1024, 128),
            'cam': ChannelAttentionModule(),
            'conv_p2': nn.Sequential(nn.Conv2d(1024, 1024, 3, padding=1, bias=False), nn.BatchNorm2d(1024)),
            'conv_c2': nn.Sequential(nn.Conv2d(1024, 1024, 3, padding=1, bias=False), nn.BatchNorm2d(1024)),
            'out': nn.Sequential(nn.Identity(), nn.Conv2d(1024, 1, 1, bias=True))
        })
        
    def forward(self, x):
        original_size = x.shape[2:]
        m = self.model
        x0 = m['conv1'](x)
        x0 = m['bn1'](x0)
        x0 = self.relu(x0)
        x0 = self.maxpool(x0)
        e1 = m['layer1'](x0)
        e2 = m['layer2'](e1)
        e3 = m['layer3'](e2)
        e4 = m['layer4'](e3)
        
        noise_input = self.constrain_conv(x)
        ne = self.noise_extractor['model']
        n0 = ne['conv1'](noise_input)
        n0 = ne['bn1'](n0)
        n0 = F.relu(n0)
        n0 = F.max_pool2d(n0, 3, stride=2, padding=1)
        n1 = ne['layer1'](n0)
        n2 = ne['layer2'](n1)
        n3 = ne['layer3'](n2)
        n4 = ne['layer4'](n3)
        
        sobel_x1 = self.sobel_x1(e1)
        sobel_y1 = self.sobel_y1(e1)
        edge1 = torch.sqrt(sobel_x1**2 + sobel_y1**2 + 1e-6)
        
        sobel_x2 = self.sobel_x2(e2)
        sobel_y2 = self.sobel_y2(e2)
        edge2 = torch.sqrt(sobel_x2**2 + sobel_y2**2 + 1e-6)
        
        sobel_x3 = self.sobel_x3(e3)
        sobel_y3 = self.sobel_y3(e3)
        edge3 = torch.sqrt(sobel_x3**2 + sobel_y3**2 + 1e-6)
        
        sobel_x4 = self.sobel_x4(e4)
        sobel_y4 = self.sobel_y4(e4)
        edge4 = torch.sqrt(sobel_x4**2 + sobel_y4**2 + 1e-6)
        
        erb1 = self.erb_db_1(e1)
        erb2 = self.erb_db_2(e2)
        erb3 = self.erb_db_3(e3)
        erb4 = self.erb_db_4(e4)
        
        erb4_up = F.interpolate(erb4, size=erb3.shape[2:], mode='bilinear', align_corners=True)
        erb3_fused = self.erb_trans_3(erb3 + erb4_up)
        
        erb3_up = F.interpolate(erb3_fused, size=erb2.shape[2:], mode='bilinear', align_corners=True)
        erb2_fused = self.erb_trans_2(erb2 + erb3_up)
        
        erb2_up = F.interpolate(erb2_fused, size=erb1.shape[2:], mode='bilinear', align_corners=True)
        erb1_fused = self.erb_trans_1(erb1 + erb2_up)
        
        erb_final = F.interpolate(erb1_fused, size=original_size, mode='bilinear', align_corners=True)
        
        e4_up = F.interpolate(e4, size=e2.shape[2:], mode='bilinear', align_corners=True)
        n4_up = F.interpolate(n4, size=n2.shape[2:], mode='bilinear', align_corners=True)
        
        concat_features = torch.cat([e4_up, n4_up], dim=1)
        
        p1 = self.head['conv_p1'](concat_features)
        c1 = self.head['conv_c1'](concat_features)
        
        pam_out = self.head['pam'](p1)
        pam_out = self.head['conv_p2'](pam_out)
        
        cam_out = self.head['cam'](c1)
        cam_out = self.head['conv_c2'](cam_out)
        
        out = self.head['out'](pam_out)
        mask = torch.sigmoid(out)
        mask = F.interpolate(mask, size=original_size, mode='bilinear', align_corners=True)
        
        return mask, erb_final


class MVSSNetSimplified(nn.Module):
    def __init__(self, pretrained=True):
        super().__init__()
        from torchvision.models import resnet50, ResNet50_Weights
        backbone = resnet50(weights=ResNet50_Weights.IMAGENET1K_V1 if pretrained else None)
        self.conv1 = backbone.conv1
        self.bn1 = backbone.bn1
        self.relu = backbone.relu
        self.maxpool = backbone.maxpool
        self.layer1 = backbone.layer1
        self.layer2 = backbone.layer2
        self.layer3 = backbone.layer3
        self.layer4 = backbone.layer4
        
        self.decoder4 = nn.Sequential(nn.Conv2d(2048, 256, 3, padding=1), nn.BatchNorm2d(256), nn.ReLU())
        self.decoder3 = nn.Sequential(nn.Conv2d(512 + 256, 128, 3, padding=1), nn.BatchNorm2d(128), nn.ReLU())
        self.decoder2 = nn.Sequential(nn.Conv2d(512 + 128, 64, 3, padding=1), nn.BatchNorm2d(64), nn.ReLU())
        self.decoder1 = nn.Sequential(nn.Conv2d(256 + 64, 32, 3, padding=1), nn.BatchNorm2d(32), nn.ReLU())
        self.final = nn.Sequential(nn.Conv2d(32, 1, 1), nn.Sigmoid())
        
    def forward(self, x):
        original_size = x.shape[2:]
        x = self.conv1(x)
        x = self.bn1(x)
        x = self.relu(x)
        x = self.maxpool(x)
        e1 = self.layer1(x)
        e2 = self.layer2(e1)
        e3 = self.layer3(e2)
        e4 = self.layer4(e3)
        
        d4 = self.decoder4(e4)
        d4_up = F.interpolate(d4, size=e3.shape[2:], mode='bilinear', align_corners=True)
        
        d3 = self.decoder3(torch.cat([e3[:, :512], d4_up], dim=1))
        d3_up = F.interpolate(d3, size=e2.shape[2:], mode='bilinear', align_corners=True)
        
        d2 = self.decoder2(torch.cat([e2, d3_up], dim=1))
        d2_up = F.interpolate(d2, size=e1.shape[2:], mode='bilinear', align_corners=True)
        
        d1 = self.decoder1(torch.cat([e1, d2_up], dim=1))
        d1_up = F.interpolate(d1, size=original_size, mode='bilinear', align_corners=True)
        
        mask = self.final(d1_up)
        return mask, mask
