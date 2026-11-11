package com.trademall.modules.address.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.address.entity.UserAddress;
import com.trademall.modules.address.mapper.UserAddressMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 收货地址。
 *
 * <p>「同一用户只有一个默认地址」是跨行不变量，数据库约束表达不了，只能在事务里先清后设 ——
 * 两条 UPDATE 分开提交的话，并发下会出现两个默认地址。
 */
@Service
@RequiredArgsConstructor
public class AddressService {

    private static final Pattern PHONE = Pattern.compile("^1[3-9]\\d{9}$");

    private final UserAddressMapper addressMapper;

    /** 当前用户地址列表：默认地址排最前，其余按创建时间倒序 */
    public List<Map<String, Object>> list() {
        Long userId = requireUserId();
        return addressMapper.selectList(Wrappers.<UserAddress>lambdaQuery()
                        .eq(UserAddress::getUserId, userId)
                        .orderByDesc(UserAddress::getIsDefault)
                        .orderByDesc(UserAddress::getCreateTime))
                .stream().map(this::toVO).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Long create(String receiverName, String receiverPhone, String province, String city,
                       String district, String detail, boolean setDefault) {
        Long userId = requireUserId();
        checkPhone(receiverPhone);
        if (receiverName == null || receiverName.isBlank()) {
            throw new BizException("收货人不能为空");
        }
        if (detail == null || detail.isBlank()) {
            throw new BizException("详细地址不能为空");
        }
        UserAddress address = new UserAddress();
        address.setUserId(userId);
        address.setReceiverName(receiverName.trim());
        address.setReceiverPhone(receiverPhone.trim());
        address.setProvince(nullToEmpty(province));
        address.setCity(nullToEmpty(city));
        address.setDistrict(nullToEmpty(district));
        address.setDetail(detail.trim());
        address.setIsDefault(setDefault ? UserAddress.DEFAULT_YES : UserAddress.DEFAULT_NO);
        address.setCreateTime(LocalDateTime.now());
        address.setUpdateTime(LocalDateTime.now());
        if (setDefault) {
            clearDefault(userId);
        }
        addressMapper.insert(address);
        return address.getId();
    }

    @Transactional(rollbackFor = Exception.class)
    public void update(Long id, String receiverName, String receiverPhone, String province, String city,
                       String district, String detail, boolean setDefault) {
        Long userId = requireUserId();
        UserAddress exist = requireOwned(id, userId);
        checkPhone(receiverPhone);
        if (receiverName == null || receiverName.isBlank()) {
            throw new BizException("收货人不能为空");
        }
        if (detail == null || detail.isBlank()) {
            throw new BizException("详细地址不能为空");
        }
        UserAddress patch = new UserAddress();
        patch.setId(exist.getId());
        patch.setReceiverName(receiverName.trim());
        patch.setReceiverPhone(receiverPhone.trim());
        patch.setProvince(nullToEmpty(province));
        patch.setCity(nullToEmpty(city));
        patch.setDistrict(nullToEmpty(district));
        patch.setDetail(detail.trim());
        patch.setIsDefault(setDefault ? UserAddress.DEFAULT_YES : UserAddress.DEFAULT_NO);
        patch.setUpdateTime(LocalDateTime.now());
        if (setDefault) {
            clearDefault(userId);
        }
        addressMapper.updateById(patch);
    }

    /** 逻辑删除：先校验归属，再删 */
    public void delete(Long id) {
        Long userId = requireUserId();
        UserAddress exist = requireOwned(id, userId);
        addressMapper.deleteById(exist.getId());
    }

    /** 设为默认：同一事务里先把该用户所有地址的 is_default 清 0，再把目标置 1 */
    @Transactional(rollbackFor = Exception.class)
    public void setDefault(Long id) {
        Long userId = requireUserId();
        UserAddress exist = requireOwned(id, userId);
        clearDefault(userId);
        UserAddress patch = new UserAddress();
        patch.setId(exist.getId());
        patch.setIsDefault(UserAddress.DEFAULT_YES);
        patch.setUpdateTime(LocalDateTime.now());
        addressMapper.updateById(patch);
    }

    private void clearDefault(Long userId) {
        addressMapper.update(null, Wrappers.<UserAddress>lambdaUpdate()
                .eq(UserAddress::getUserId, userId)
                .eq(UserAddress::getIsDefault, UserAddress.DEFAULT_YES)
                .set(UserAddress::getIsDefault, UserAddress.DEFAULT_NO)
                .set(UserAddress::getUpdateTime, LocalDateTime.now()));
    }

    private UserAddress requireOwned(Long id, Long userId) {
        UserAddress address = addressMapper.selectOne(Wrappers.<UserAddress>lambdaQuery()
                .eq(UserAddress::getId, id)
                .eq(UserAddress::getUserId, userId));
        if (address == null) {
            throw new BizException(403, "无权操作该收货地址");
        }
        return address;
    }

    private void checkPhone(String phone) {
        if (phone == null || !PHONE.matcher(phone.trim()).matches()) {
            throw new BizException("手机号格式不正确");
        }
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private Map<String, Object> toVO(UserAddress address) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", address.getId());
        vo.put("receiverName", address.getReceiverName());
        vo.put("receiverPhone", address.getReceiverPhone());
        vo.put("province", address.getProvince());
        vo.put("city", address.getCity());
        vo.put("district", address.getDistrict());
        vo.put("detail", address.getDetail());
        vo.put("isDefault", address.getIsDefault());
        vo.put("createTime", address.getCreateTime());
        return vo;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
