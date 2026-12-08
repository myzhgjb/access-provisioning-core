package com.myzhgjb.access;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 权限开通工作台入口。
 *
 * <p>最小权限 + 到期回收：申请必须落在权限模板内，超出模板要额外审批；
 * 申请人与审批人不能是同一人；开通幂等不重复授权；临时权限到期自动回收。</p>
 */
@SpringBootApplication
public class AccessProvisioningApplication {

    public static void main(String[] args) {
        SpringApplication.run(AccessProvisioningApplication.class, args);
    }
}
