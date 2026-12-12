"""Char-CNN word encoder + BiGRU over words; BIO tag head per word and a multi-label intent head."""
import torch, torch.nn as nn

CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
PAD, UNK = 0, 1
MAX_CHARS = 12


def char_ids(tok):
    return [CHARS.index(c) + 2 if c in CHARS else UNK for c in tok[:MAX_CHARS]] + [PAD] * (MAX_CHARS - min(len(tok), MAX_CHARS))


class Parser(nn.Module):
    def __init__(self, n_tags, n_intents, ce=24, cf=96, h=96):
        super().__init__()
        self.emb = nn.Embedding(len(CHARS) + 2, ce, padding_idx=PAD)
        self.convs = nn.ModuleList([nn.Conv1d(ce, cf, k, padding=k // 2) for k in (2, 3, 4)])
        self.proj = nn.Linear(3 * cf, h)
        self.gru = nn.GRU(h, h, num_layers=2, batch_first=True, bidirectional=True, dropout=0.15)
        self.drop = nn.Dropout(0.2)
        self.tag = nn.Linear(2 * h, n_tags)
        self.intent = nn.Linear(4 * h, n_intents)

    def forward(self, chars, mask):  # chars [B,W,C] int64, mask [B,W] float
        B, W, C = chars.shape
        x = self.emb(chars.reshape(B * W, C)).transpose(1, 2)
        x = torch.cat([torch.relu(c(x)).amax(dim=2) for c in self.convs], 1)
        x = torch.relu(self.proj(x)).reshape(B, W, -1)
        y, _ = self.gru(self.drop(x))
        y = self.drop(y)
        m = mask.unsqueeze(-1)
        mean = (y * m).sum(1) / m.sum(1).clamp(min=1)
        mx = (y + (m - 1) * 1e4).amax(1)
        return self.tag(y), self.intent(torch.cat([mean, mx], 1))
