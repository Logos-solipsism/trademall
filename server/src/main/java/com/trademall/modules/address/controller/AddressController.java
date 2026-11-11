package com.trademall.modules.address.controller;

import com.trademall.common.result.R;
import com.trademall.modules.address.service.AddressService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "收货地址")
@RestController
@RequestMapping("/api/address")
@RequiredArgsConstructor
public class AddressController {

    private final AddressService addressService;

    @Operation(summary = "我的地址列表（默认地址在最前）")
    @GetMapping
    public R<List<Map<String, Object>>> list() {
        return R.ok(addressService.list());
    }

    @Operation(summary = "新增地址（设为默认会先清掉原默认）")
    @PostMapping
    public R<Long> create(@RequestBody @Validated AddressRequest request) {
        return R.ok(addressService.create(request.receiverName(), request.receiverPhone(),
                request.province(), request.city(), request.district(), request.detail(),
                Boolean.TRUE.equals(request.setDefault())));
    }

    @Operation(summary = "修改地址")
    @PutMapping("/{id}")
    public R<Void> update(@PathVariable Long id, @RequestBody @Validated AddressRequest request) {
        addressService.update(id, request.receiverName(), request.receiverPhone(),
                request.province(), request.city(), request.district(), request.detail(),
                Boolean.TRUE.equals(request.setDefault()));
        return R.ok();
    }

    @Operation(summary = "删除地址（逻辑删除）")
    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        addressService.delete(id);
        return R.ok();
    }

    @Operation(summary = "设为默认地址")
    @PutMapping("/{id}/default")
    public R<Void> setDefault(@PathVariable Long id) {
        addressService.setDefault(id);
        return R.ok();
    }

    /** setDefault 用 null 表示「不改默认状态」，只有显式 true 才去清旧默认 */
    public record AddressRequest(@NotBlank String receiverName, @NotBlank String receiverPhone,
                                 String province, String city, String district, @NotBlank String detail,
                                 Boolean setDefault) {
    }
}
