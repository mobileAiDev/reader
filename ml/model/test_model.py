"""Unit tests for V9Tokenizer, NovelGuardNet, and ONNX export parity."""

from __future__ import annotations

import json
import unittest
from pathlib import Path

import torch

from ml.model.novel_guard_net import (
    DEFAULT_PRETRAINED_BASE_BIN,
    DEFAULT_PRETRAINED_BIN,
    ONNX_OUTPUT_NAMES,
    NovelGuardConfig,
    NovelGuardNet,
)
from ml.model.tokenizer import SPECIAL_TOKENS, V9Tokenizer

GOLDEN_PATH = Path(__file__).resolve().parent / "golden_tokenizer_cases.json"


class TestV9Tokenizer(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tok = V9Tokenizer()

    def test_special_token_ids(self) -> None:
        self.assertEqual(self.tok.vocab_size, 12000)
        for token, expected_id in SPECIAL_TOKENS.items():
            self.assertEqual(self.tok.encode(token), [expected_id])

    def test_atomic_entity_tokens_embedded_in_text(self) -> None:
        ids = self.tok.encode("你好[ENT_PER]在[ENT_LOC]加入[ENT_ORG]！")
        self.assertIn(SPECIAL_TOKENS["[ENT_PER]"], ids)
        self.assertIn(SPECIAL_TOKENS["[ENT_LOC]"], ids)
        self.assertIn(SPECIAL_TOKENS["[ENT_ORG]"], ids)
        self.assertEqual(ids.count(SPECIAL_TOKENS["[ENT_PER]"]), 1)

    def test_pack_chapter_merging_and_truncation(self) -> None:
        paras = [f"第{i}段内容测试长短合并。" * (1 if i % 3 else 4) for i in range(120)]
        packed = self.tok.pack_chapter(
            prev_tail="上一章尾巴" * 60,
            paragraphs=paras,
            next_head="下一章开头" * 60,
            max_seq_len=1280,
            max_paras=96,
            pad_to_max_len=True,
            pad_to_max_paras=True,
        )
        self.assertEqual(len(packed["input_ids"]), 1280)
        self.assertEqual(len(packed["attention_mask"]), 1280)
        self.assertEqual(len(packed["segment_ids"]), 1280)
        self.assertEqual(len(packed["para_positions"]), 96)
        self.assertEqual(len(packed["para_mask"]), 96)
        self.assertGreaterEqual(packed["actual_num_paras"], 12)
        self.assertLessEqual(packed["actual_num_paras"], 96)
        self.assertTrue(packed["was_truncated"])
        self.assertLessEqual(packed["actual_seq_len"], 1280)
        self.assertEqual(packed["para_spans"][0][0], 0)
        self.assertEqual(packed["para_spans"][-1][1], 120)

        packed_4096 = self.tok.pack_chapter(
            prev_tail="上一章尾巴" * 60,
            paragraphs=paras,
            next_head="下一章开头" * 60,
            max_seq_len=4096,
            max_paras=96,
        )
        self.assertEqual(packed_4096["actual_num_paras"], 96)
        self.assertFalse(packed_4096["was_truncated"])

        # Verify pure contiguous prefix slicing (no head+tail seam smash) on a long single paragraph
        long_p = "甲" * 100 + "乙" * 100
        toks = self.tok.encode(long_p)
        single_packed = self.tok.pack_chapter(None, [long_p], None, max_seq_len=64, max_paras=16)
        body = [x for x, s in zip(single_packed["input_ids"], single_packed["segment_ids"]) if s == 2][1:]
        self.assertEqual(body, toks[: len(body)])

        # Verify omnibus ~15,000-char chapter uses cohesive 96-tok slots (prevents fake soup on long chapters)
        omni_paras = [f"第{i}段风姿长章叙事推进，少年剑客穿行于古城长街与客栈之间，细察风云变幻。" * 2 for i in range(180)]
        omni_packed_1280 = self.tok.pack_chapter(
            prev_tail="上一章尾巴" * 60,
            paragraphs=omni_paras,
            next_head="下一章开头" * 60,
            max_seq_len=1280,
            max_paras=96,
        )
        est_budget_1280 = 1280 - 2 - 120 - 120
        self.assertLessEqual(omni_packed_1280["actual_num_paras"], max(12, est_budget_1280 // 96))
        self.assertGreaterEqual(omni_packed_1280["actual_num_paras"], 12)
        omni_packed_2048 = self.tok.pack_chapter(
            prev_tail="上一章尾巴" * 60,
            paragraphs=omni_paras,
            next_head="下一章开头" * 60,
            max_seq_len=2048,
            max_paras=96,
        )
        est_budget_2048 = 2048 - 2 - 120 - 120
        self.assertLessEqual(omni_packed_2048["actual_num_paras"], max(12, est_budget_2048 // 96))
        self.assertGreaterEqual(omni_packed_2048["actual_num_paras"], 12)

    def test_golden_cases_file_exists_and_valid(self) -> None:
        self.assertTrue(GOLDEN_PATH.exists())
        data = json.loads(GOLDEN_PATH.read_text(encoding="utf-8"))
        self.assertEqual(data["num_cases"], 100)
        for case in data["cases"][:5]:
            re_1280 = self.tok.pack_chapter(
                case["prev_tail"], case["paragraphs"], case["next_head"], max_seq_len=1280, max_paras=96
            )
            self.assertEqual(re_1280["input_ids"], case["packed_1280"]["input_ids"])
            self.assertEqual(re_1280["para_positions"], case["packed_1280"]["para_positions"])


class TestNovelGuardNet(unittest.TestCase):
    def test_pretrained_load_and_forward_train(self) -> None:
        model = NovelGuardNet(pretrained_bin=DEFAULT_PRETRAINED_BIN)
        self.assertEqual(model.pretrained_load_report["num_loaded"], 38)
        self.assertEqual(model.pretrained_load_report["missing_keys"], [])
        self.assertEqual(model.pretrained_load_report["unexpected_keys"], [])

        tok = V9Tokenizer()
        packed = tok.pack_chapter(
            prev_tail="上一章结尾。",
            paragraphs=["第一段内容。", "第二段出现[ENT_PER]的描写。", "第三段收尾。"],
            next_head="下一章开头。",
            max_seq_len=256,
            max_paras=16,
            pad_to_max_len=True,
            pad_to_max_paras=True,
        )
        batch = {
            "input_ids": torch.tensor([packed["input_ids"]], dtype=torch.long),
            "attention_mask": torch.tensor([packed["attention_mask"]], dtype=torch.long),
            "segment_ids": torch.tensor([packed["segment_ids"]], dtype=torch.long),
            "para_positions": torch.tensor([packed["para_positions"]], dtype=torch.long),
            "para_mask": torch.tensor([packed["para_mask"]], dtype=torch.float32),
            "mem_style_in": torch.zeros(1, 8, 384, dtype=torch.float32),
            "mem_plot_in": torch.zeros(1, 16, 384, dtype=torch.float32),
        }
        train_out = model.forward_train(**batch, grl_lambda=0.5)
        for key in ONNX_OUTPUT_NAMES:
            self.assertIn(key, train_out)
            self.assertTrue(torch.isfinite(train_out[key]).all())
        self.assertIn("book_adv_logits", train_out)
        self.assertIn("genre_adv_logits", train_out)

    def test_base_12l_768d_pretrained_load_and_forward(self) -> None:
        cfg = NovelGuardConfig(
            vocab_size=12000,
            hidden_size=768,
            mem_dim=384,
            num_hidden_layers=12,
            num_attention_heads=12,
            intermediate_size=3072,
            probe_layers=(9, 10, 11),
            head_hidden_size=256,
        )
        model = NovelGuardNet(config=cfg, pretrained_bin=DEFAULT_PRETRAINED_BASE_BIN)
        self.assertEqual(model.pretrained_load_report["num_loaded"], 74)
        self.assertEqual(model.pretrained_load_report["missing_keys"], [])
        self.assertEqual(model.pretrained_load_report["unexpected_keys"], [])

        tok = V9Tokenizer()
        packed = tok.pack_chapter(
            prev_tail="上一章结尾。",
            paragraphs=["第一段内容。", "第二段出现[ENT_PER]的描写。", "第三段收尾。"],
            next_head="下一章开头。",
            max_seq_len=256,
            max_paras=16,
            pad_to_max_len=True,
            pad_to_max_paras=True,
        )
        batch = {
            "input_ids": torch.tensor([packed["input_ids"]], dtype=torch.long),
            "attention_mask": torch.tensor([packed["attention_mask"]], dtype=torch.long),
            "segment_ids": torch.tensor([packed["segment_ids"]], dtype=torch.long),
            "para_positions": torch.tensor([packed["para_positions"]], dtype=torch.long),
            "para_mask": torch.tensor([packed["para_mask"]], dtype=torch.float32),
            "mem_style_in": torch.zeros(1, 8, 384, dtype=torch.float32),
            "mem_plot_in": torch.zeros(1, 16, 384, dtype=torch.float32),
        }
        train_out = model.forward_train(**batch, grl_lambda=0.5)
        onnx_out = model.eval()(**batch)
        self.assertEqual(len(onnx_out), len(ONNX_OUTPUT_NAMES))
        out_map = dict(zip(ONNX_OUTPUT_NAMES, onnx_out))
        self.assertEqual(tuple(out_map["mem_style_next"].shape), (1, 8, 384))
        self.assertEqual(tuple(out_map["mem_plot_next"].shape), (1, 16, 384))
        self.assertEqual(tuple(train_out["style_vec"].shape), (1, 128))
        for t in onnx_out:
            self.assertTrue(torch.isfinite(t).all())

    def test_selective_para_probe_matches_full_softmax_gather(self) -> None:
        model = NovelGuardNet(pretrained_bin=DEFAULT_PRETRAINED_BIN).eval()
        layer = model.layers[3]
        b, l_tot, h = 1, 64, model.config.hidden_size
        x = torch.randn(b, l_tot, h)
        cos_pos = torch.ones(1, 1, l_tot, model.config.head_dim)
        sin_pos = torch.zeros(1, 1, l_tot, model.config.head_dim)
        attn_bias = torch.zeros(b, 1, 1, l_tot)
        attn_bias[:, :, :, -5:] = -1e9
        para_q_idx = torch.tensor([[25, 31, 45]], dtype=torch.long)

        with torch.no_grad():
            out_none, probs_none = layer(x, cos_pos, sin_pos, attn_bias, para_q_idx=None)
            self.assertIsNone(probs_none)

            out_sel, para_probs = layer(x, cos_pos, sin_pos, attn_bias, para_q_idx=para_q_idx)
            self.assertIsNotNone(para_probs)
            self.assertEqual(tuple(para_probs.shape), (b, model.config.num_attention_heads, 3, l_tot))
            self.assertTrue(torch.allclose(out_none, out_sel, atol=1e-6))

            from ml.model.novel_guard_net import rotate_half

            q = layer.query(x).view(b, l_tot, layer.num_heads, layer.head_dim).transpose(1, 2)
            k = layer.key(x).view(b, l_tot, layer.num_heads, layer.head_dim).transpose(1, 2)
            q = q * cos_pos + rotate_half(q) * sin_pos
            k = k * cos_pos + rotate_half(k) * sin_pos
            full_probs = torch.softmax(torch.matmul(q, k.transpose(-1, -2)).float() * layer.scale + attn_bias, dim=-1)
            gathered = torch.gather(
                full_probs,
                dim=2,
                index=para_q_idx[:, None, :, None].expand(b, layer.num_heads, 3, l_tot),
            )
            self.assertLess(float((para_probs - gathered).abs().max()), 1e-6)


if __name__ == "__main__":
    unittest.main()
