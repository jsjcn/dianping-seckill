package com.hmdp.utils;

import cn.hutool.json.JSONUtil;
import com.aliyun.dypnsapi20170525.Client;
import com.aliyun.dypnsapi20170525.models.SendSmsVerifyCodeRequest;
import com.aliyun.dypnsapi20170525.models.SendSmsVerifyCodeResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class AliyunDypnsSmsUtils {

    private final Client dypnsClient;

    @Value("${aliyun.dypns.sign-name}")
    private String signName;

    @Value("${aliyun.dypns.template-code}")
    private String templateCode;

    @Value("${aliyun.dypns.country-code}")
    private String countryCode;

    @Value("${aliyun.dypns.valid-time}")
    private Long validTime;

    @Value("${aliyun.dypns.min}")
    private String min;

    public boolean sendCode(String phone, String code) {
        try {
            String templateParam = JSONUtil.createObj()
                    .set("code", code)
                    .set("min", min)
                    .toString();

            SendSmsVerifyCodeRequest request = new SendSmsVerifyCodeRequest()
                    .setCountryCode(countryCode)
                    .setPhoneNumber(phone)
                    .setSignName(signName)
                    .setTemplateCode(templateCode)
                    .setTemplateParam(templateParam)
                    .setValidTime(validTime)
                    .setCodeLength(6L)
                    .setCodeType(1L);

            log.info("准备发送阿里云免资质短信，phone={}，signName={}，templateCode={}，templateParam={}",
                    phone, signName, templateCode, templateParam);

            SendSmsVerifyCodeResponse response = dypnsClient.sendSmsVerifyCode(request);

            if (response == null || response.body == null) {
                log.error("阿里云短信发送失败：response 或 response.body 为空");
                return false;
            }

            if (!Boolean.TRUE.equals(response.body.success) || !"OK".equals(response.body.code)) {
                log.error("阿里云短信发送失败，code={}，message={}，requestId={}",
                        response.body.code,
                        response.body.message,
                        response.body.requestId);
                return false;
            }

            log.info("阿里云短信发送成功，phone={}，requestId={}",
                    phone,
                    response.body.requestId);

            return true;
        } catch (Exception e) {
            log.error("调用阿里云免资质短信接口异常，phone={}", phone, e);
            return false;
        }
    }
}