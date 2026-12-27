-- 桌面只通过订阅上网，去掉上游代理和直连。原来用这两种方式的桌面，正在运行的不受影响，填写订阅链接后才能再次启动。
ALTER TABLE desktop_instance
    DROP COLUMN proxy_type,
    DROP COLUMN proxy_host,
    DROP COLUMN proxy_port,
    DROP COLUMN proxy_username,
    DROP COLUMN proxy_password;
COMMENT ON COLUMN desktop_instance.subscription_url IS '订阅链接，为空时要先填写才能启动。拿到它就能使用整个订阅，不能返回给前端';

DELETE FROM sys_config WHERE config_key IN ('desktop.proxy.host', 'desktop.proxy.port');
UPDATE sys_config SET remark = '桌面用它连接订阅里的节点，本机没有时自动拉取' WHERE config_key = 'desktop.image.proxy';
