package com.lingcanvas.enums;

/**
 * @description: 接口返回code码
 * @author: 阿星不是程序员
 **/
public enum BaseCode {
    /**
     * 基础code码
     * */
    SUCCESS(0, "OK"),

    SYSTEM_ERROR(-1,"系统异常，请稍后重试"),

    UID_WORK_ID_ERROR(500,"uid_work_id设置失败"),

    NAME_PASSWORD_ERROR(501,"账号名或登录密码不正确"),

    INITIALIZE_HANDLER_STRATEGY_NOT_EXIST(502,"初始化操作策略不存在"),

    VERIFY_CAPTCHA_ID_NOT_EXIST(503,"校验验证码id不存在"),

    VERIFY_CAPTCHA_EMPTY(504,"二次校验验证码的参数为空"),

    POINT_JSON_EMPTY(505,"点坐标为空"),

    CAPTCHA_TOKEN_JSON_EMPTY(506,"验证码token为空"),

    LOAD_BALANCER_NOT_EXIST(507,"负载均衡器不存在"),

    SERVER_LIST_NOT_EXIST(508,"服务列表不存在"),

    TWO_PASSWORDS_DIFFERENT(509,"两次输入的密码不同"),

    CHANNEL_DATA_NOT_EXIST(512,"没有找到ChannelData"),

    OPERATION_IS_TOO_FREQUENT_PLEASE_TRY_AGAIN_LATER(513,"操作太频繁，请稍后再试"),

    THREAD_INTERRUPTED(514,"线程中断错误"),

    EXECUTE_TIME_OUT(515,"执行超时"),

    LOGIN_USER_NOT_EXIST(516,"用户没有登录"),

    ONLY_SIGNATURE_ACCESS_IS_ALLOWED(517,"只允许签名访问"),

    MOBILE_ERROR_COUNT_TOO_MANY(518,"手机号输入错误次数过多，请稍后重试"),

    EMAIL_ERROR_COUNT_TOO_MANY(519,"邮箱输入错误次数过多，请稍后重试"),

    RSA_SIGN_ERROR(10000,"rsa签名验证失败"),

    RSA_DECRYPT_ERROR(10001,"rsa解密失败"),

    RSA_ENCRYPT_ERROR(10002,"rsa加密失败"),

    AES_ERROR(10003,"aes验证失败"),

    CUSTOM_ENABLED_RULE_EMPTY(10004,"customEnabledRule为空"),

    I_LOAD_BALANCER_RULE_EMPTY(10005,"iLoadBalancer为空"),

    SERVER_LIST_EMPTY(10006,"serverList为空，请检查灰度代码或者服务是否异常下线"),

    CHANNEL_DATA(10050,"渠道数据为空"),

    ARGUMENT_EMPTY(10051,"基础参数为空"),

    HEAD_ARGUMENT_EMPTY(10052,"请求头基础参数为空"),

    CODE_EMPTY(10053,"code参数为空"),

    PARAMETER_ERROR(10054,"参数验证异常"),

    TOKEN_EXPIRE(10055,"token过期"),

    API_RULE_TRIGGER(10056,"用户调用太过频繁，稍后再试"),

    API_RULE_TIME_WINDOW_INTERSECT(10057,"已有的时间范围已经包含"),

    USER_AUTHENTICATION(10058,"用户已认证"),

    SUBMIT_FREQUENT(20000,"执行频繁，请稍后再试"),

    USER_MOBILE_AND_EMAIL_NOT_EXIST(20001,"用户手机和邮箱需要选择一个"),

    USER_MOBILE_EMPTY(20002,"用户手机号不存在"),
    USER_EXIST(20003,"用户已存在"),

    DEPARTMENT_STRATEGY(30002,"departmentStrategy策略实现未找到"),

    PRODUCT_STOCK_NOT_ENOUGH(30003,"库存不足"),

    JOB_INFO_NOT_EXIST(30004,"jobInfo不存在"),

    MESSAGE_PLATFORM_NOT_EXIST(30005,"消息平台不存在"),

    GENERATE_STRATEGY_NOT_EXIST(30006,"执行的生成策略不存在"),

    REJECT_STRATEGY_NOT_EXIST(30007,"执行的拒绝策略不存在"),

    USER_EMPTY(60004,"用户不存在"),

    NOT_FOUND(60007,"not found api %s %s"),

    GENERATE_RSA_SIGN_ERROR(60008,"RSA 签名生成失败"),

    RPC_RESULT_DATA_EMPTY(40009,"rpc服务返回数据为空"),

    COMPOSITE_NOT_EXIST(40012,"通用验证不存在"),

    USER_REGISTER_FREQUENCY(40013,"用户注册频繁"),

    USER_ID_NOT_EXIST(70001,"user_id的值不存在"),

    USER_EMAIL_NOT_EXIST(70002,"用户邮箱不存在"),

    NOT_FOUND_GENE(70003,"没有找到基因"),

    SERVICE_LOCK_FAIL(70004,"分布式锁加锁失败"),
    ;

    private final Integer code;

    private String msg = "";

    BaseCode(Integer code, String msg) {
        this.code = code;
        this.msg = msg;
    }

    public Integer getCode() {
        return this.code;
    }

    public String getMsg() {
        return this.msg == null ? "" : this.msg;
    }

    public static String getMsg(Integer code) {
        for (BaseCode re : BaseCode.values()) {
            if (re.code.intValue() == code.intValue()) {
                return re.msg;
            }
        }
        return "";
    }

    public static BaseCode getRc(Integer code) {
        for (BaseCode re : BaseCode.values()) {
            if (re.code.intValue() == code.intValue()) {
                return re;
            }
        }
        return null;
    }
}
