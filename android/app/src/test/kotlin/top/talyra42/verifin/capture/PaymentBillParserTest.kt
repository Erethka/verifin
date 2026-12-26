package top.talyra42.verifin.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentBillParserTest {

    @Test
    fun parsesWechatPaymentSuccessPageWithSplitCurrencySymbol() {
        val nodes = listOf(
            "支付成功",
            "瑞幸咖啡(科技园店)",
            "¥",
            "18.50",
            "支付方式",
            "零钱",
            "完成",
        )
        val outcome = PaymentBillParser.parseAccessibilityNodes(
            packageName = PaymentBillParser.PKG_WECHAT,
            rawNodes = nodes,
            timestampMs = 1_000L,
        )
        assertTrue(outcome is ParseOutcome.Matched)
        val bill = (outcome as ParseOutcome.Matched).bill
        assertEquals(1850L, bill.amountCents)
        assertEquals("expense", bill.type)
        assertEquals("瑞幸咖啡(科技园店)", bill.merchant)
        assertEquals("零钱", bill.payChannel)
        assertEquals("wechat", bill.sourceApp)
    }

    @Test
    fun parsesAlipayPaymentSuccessPageWithBankCard() {
        val nodes = listOf(
            "付款成功",
            "￥42.80",
            "收款方",
            "美团外卖",
            "付款方式",
            "招商银行(8899)",
            "完成",
        )
        val outcome = PaymentBillParser.parseAccessibilityNodes(
            packageName = PaymentBillParser.PKG_ALIPAY,
            rawNodes = nodes,
            timestampMs = 2_000L,
        )
        assertTrue(outcome is ParseOutcome.Matched)
        val bill = (outcome as ParseOutcome.Matched).bill
        assertEquals(4280L, bill.amountCents)
        assertEquals("expense", bill.type)
        assertEquals("美团外卖", bill.merchant)
        assertEquals("招商银行(8899)", bill.payChannel)
        assertEquals("alipay", bill.sourceApp)
    }

    @Test
    fun blocksPasswordAndHistoryBillDetailScreens() {
        val passwordNodes = listOf("输入支付密码", "瑞幸咖啡", "¥18.50", "支付成功")
        val passwordResult = PaymentBillParser.parseAccessibilityNodes(
            PaymentBillParser.PKG_WECHAT,
            passwordNodes,
        )
        assertTrue(passwordResult is ParseOutcome.Ignored)

        val historyNodes = listOf(
            "账单详情",
            "支付成功",
            "¥28.00",
            "交易单号",
            "4200001234567890",
        )
        val historyResult = PaymentBillParser.parseAccessibilityNodes(
            PaymentBillParser.PKG_WECHAT,
            historyNodes,
        )
        assertTrue(historyResult is ParseOutcome.Ignored)
    }

    @Test
    fun parsesWechatReceiptAndAlipayNotificationAndFiltersChat() {
        val receipt = PaymentBillParser.parseNotification(
            packageName = PaymentBillParser.PKG_WECHAT,
            title = "微信收款助手",
            content = "微信支付收款120.00元(朋友到店)",
        )
        assertTrue(receipt is ParseOutcome.Matched)
        val receiptBill = (receipt as ParseOutcome.Matched).bill
        assertEquals(12000L, receiptBill.amountCents)
        assertEquals("income", receiptBill.type)

        val alipayNotice = PaymentBillParser.parseNotification(
            packageName = PaymentBillParser.PKG_ALIPAY,
            title = "支付宝交易提醒",
            content = "你使用花呗向霸王茶姬付款20.00元",
        )
        assertTrue(alipayNotice is ParseOutcome.Matched)
        val alipayBill = (alipayNotice as ParseOutcome.Matched).bill
        assertEquals(2000L, alipayBill.amountCents)
        assertEquals("expense", alipayBill.type)
        assertEquals("霸王茶姬", alipayBill.merchant)
        assertEquals("花呗", alipayBill.payChannel)

        val chatMsg = PaymentBillParser.parseNotification(
            packageName = PaymentBillParser.PKG_WECHAT,
            title = "张三",
            content = "刚刚给你付款50.00元记得查收",
        )
        assertTrue(chatMsg is ParseOutcome.Ignored)
    }

    @Test
    fun parsesWechatPersonalTransferResultPage() {
        val nodes = listOf(
            "待张三确认收款",
            "¥",
            "0.01",
            "转账时间",
            "完成",
        )
        val outcome = PaymentBillParser.parseAccessibilityNodes(
            packageName = PaymentBillParser.PKG_WECHAT,
            rawNodes = nodes,
            timestampMs = 3_000L,
        )
        assertTrue(outcome is ParseOutcome.Matched)
        val bill = (outcome as ParseOutcome.Matched).bill
        assertEquals(1L, bill.amountCents)
        assertEquals("expense", bill.type)
        assertEquals("转账给 张三", bill.merchant)
    }

    @Test
    fun deduplicatesCrossChannelAndAllowsDistinctSameChannelBills() {
        var now = 10_000L
        val dedup = BillDeduplicator(
            crossChannelWindowMs = 45_000L,
            sameChannelWindowMs = 12_000L,
            clockMs = { now },
        )
        val redPacket = ParsedPaymentBill(
            amountCents = 1L,
            type = "expense",
            merchant = "微信红包",
            payChannel = "微信零钱",
            sourceApp = "wechat",
            sourceLabel = "微信",
            channel = "accessibility",
            timestampMs = now,
            rawSummary = "rp",
        )
        val transferSameAmount = redPacket.copy(merchant = "转账给 张三", timestampMs = now + 5_000L)
        val notifSameBill = redPacket.copy(channel = "notification", timestampMs = now + 2_000L)

        // 首次红包放行
        assertFalse(dedup.isDuplicate(redPacket))
        // 跨通道通知同金额 45s 内去重
        now += 2_000L
        assertTrue(dedup.isDuplicate(notifSameBill))
        // 同通道不同商户（紧接着发 0.01 好友转账）不应被误去重
        now += 3_000L
        assertFalse(dedup.isDuplicate(transferSameAmount))
        // 同通道同商户 12s 内去重，超过 12s 放行
        assertTrue(dedup.isDuplicate(transferSameAmount))
        now += 13_000L
        assertFalse(dedup.isDuplicate(transferSameAmount))
    }

    @Test
    fun extractsDraftAmountAndPeerFromWechatTransferOcrLines() {
        val ocrLines = listOf(
            "转账给香香乖猪猪(**宇)",
            "转账金额",
            "M0.01",
            "添加转账说明",
        )
        assertEquals(1L, PaymentBillParser.extractDraftAmountCents(ocrLines))
        assertEquals("香香乖猪猪", PaymentBillParser.extractTransferPeer(ocrLines))
    }

    @Test
    fun detectsAlipayIncomingTransferAsIncomeAndBlocksChatHistory() {
        val incomingNotice = PaymentBillParser.parseNotification(
            packageName = PaymentBillParser.PKG_ALIPAY,
            title = "支付宝通知",
            content = "张三向你转账400.00元，已存入余额",
        )
        assertTrue(incomingNotice is ParseOutcome.Matched)
        val bill = (incomingNotice as ParseOutcome.Matched).bill
        assertEquals(40000L, bill.amountCents)
        assertEquals("income", bill.type)
        assertEquals("来自 张三", bill.merchant)

        val chatHistoryNodes = listOf(
            "返回",
            "资金往来记录",
            "聊天设置",
            "¥400.00",
            "张三转账给你",
            "钱已入袋，给对方回个话",
        )
        val blocked = PaymentBillParser.parseAccessibilityNodes(
            packageName = PaymentBillParser.PKG_ALIPAY,
            rawNodes = chatHistoryNodes,
        )
        assertTrue(blocked is ParseOutcome.Ignored)

        val alipayTransferSuccess = listOf(
            "转账成功",
            "¥0.01",
            "收款方",
            "宝(张三)",
            "交易方式",
            "余额宝",
            "完成",
        )
        val outgoing = PaymentBillParser.parseAccessibilityNodes(
            packageName = PaymentBillParser.PKG_ALIPAY,
            rawNodes = alipayTransferSuccess,
        )
        assertTrue(outgoing is ParseOutcome.Matched)
        val outBill = (outgoing as ParseOutcome.Matched).bill
        assertEquals("expense", outBill.type)
        assertEquals("宝(张三)", outBill.merchant)
        assertEquals("余额宝", outBill.payChannel)
    }
}
