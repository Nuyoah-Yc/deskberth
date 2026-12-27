-- 新建桌面时自动建一个专属的虚拟网络。桌面删除、退出或换到别的网络时，专属网络一起删除。
ALTER TABLE desktop_instance ADD COLUMN own_network BOOLEAN NOT NULL DEFAULT FALSE;
COMMENT ON COLUMN desktop_instance.own_network IS 'network_id 是为这台桌面自动建的专属网络';
