package com.trademall.modules.address.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.address.entity.UserAddress;
import com.trademall.modules.address.mapper.UserAddressMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 收货地址：「一个用户只有一个默认地址」是跨行不变量，只能靠事务内先清后设保证，
 * 所以这里对调用顺序（先 update 清 0、再 insert / updateById 设 1）做显式断言。
 */
class AddressServiceTest {

    private static final Long USER_ID = 1001L;

    private final UserAddressMapper addressMapper = mock(UserAddressMapper.class);

    private AddressService service;

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动把表信息注册进去才能生成 SQL 片段 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, UserAddress.class);
    }

    @BeforeEach
    void setUp() {
        service = new AddressService(addressMapper);
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("列表只查自己的地址，默认地址排最前")
    void listFiltersByUserAndPutsDefaultFirst() {
        when(addressMapper.selectList(any())).thenReturn(List.of(address(1L, UserAddress.DEFAULT_YES)));

        List<Map<String, Object>> list = service.list();

        assertEquals(1, list.size());
        assertEquals(Integer.valueOf(UserAddress.DEFAULT_YES), list.get(0).get("isDefault"));
        ArgumentCaptor<Wrapper<UserAddress>> captor = wrapperCaptor();
        verify(addressMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("user_id"), "缺少 user_id 条件：" + sql);
        assertTrue(sql.contains("is_default"), "缺少默认地址排序：" + sql);
    }

    @Test
    @DisplayName("手机号不合规直接拒，不写库")
    void createRejectsBadPhone() {
        BizException error = assertThrows(BizException.class,
                () -> service.create("张三", "12345678901", "浙江省", "杭州市", "西湖区", "文三路 1 号", false));

        assertEquals("手机号格式不正确", error.getMessage());
        // MyBatis-Plus 3.5.19 起 BaseMapper 新增了批量重载 insert(Collection<T>) / updateById(Collection<T>)，
        // 与原有的单条 insert(T) / updateById(T) 构成重载。裸 any() 返回 null，对 T 和 Collection<T> 都合法，
        // 编译器无法选定重载 —— 于是 verify(...).insert(any()) 报 "reference to insert is ambiguous"。
        // 这里改用带类型的 any(UserAddress.class)，只命中单条重载，编译问题消除。
        // 语义不变：never() 下参数根本不参与匹配，断言强度与原写法完全一致。
        // ⚠️ 若将来把 never() 改成 times(n)/atLeastOnce()，参数就会真正参与匹配：
        //    届时不要沿用带类型的 any（null 实参匹配不上），改用具体实例或 ArgumentCaptor。
        verify(addressMapper, never()).insert(any(UserAddress.class));
    }

    @Test
    @DisplayName("新增并设为默认：先清旧默认，再插入新地址")
    void createAsDefaultClearsThenInserts() {
        when(addressMapper.update(any(), any())).thenReturn(1);

        service.create("张三", "13800138000", "浙江省", "杭州市", "西湖区", "文三路 1 号", true);

        InOrder order = inOrder(addressMapper);
        order.verify(addressMapper).update(any(), any());
        ArgumentCaptor<UserAddress> captor = ArgumentCaptor.forClass(UserAddress.class);
        order.verify(addressMapper).insert(captor.capture());
        UserAddress saved = captor.getValue();
        assertEquals(USER_ID, saved.getUserId());
        assertEquals(Integer.valueOf(UserAddress.DEFAULT_YES), saved.getIsDefault());
        assertEquals("13800138000", saved.getReceiverPhone());
    }

    @Test
    @DisplayName("新增且不设默认时不碰其他地址")
    void createWithoutDefaultDoesNotClearOthers() {
        service.create("张三", "13800138000", "浙江省", "杭州市", "西湖区", "文三路 1 号", false);

        verify(addressMapper, never()).update(any(), any());
        ArgumentCaptor<UserAddress> captor = ArgumentCaptor.forClass(UserAddress.class);
        verify(addressMapper).insert(captor.capture());
        assertEquals(Integer.valueOf(UserAddress.DEFAULT_NO), captor.getValue().getIsDefault());
    }

    @Test
    @DisplayName("改别人家的地址被 403 拦住")
    void updateRejectsForeignAddress() {
        when(addressMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class,
                () -> service.update(9L, "张三", "13800138000", "浙江省", "杭州市", "西湖区", "文三路 1 号", false));

        assertEquals(403, error.getCode());
        assertEquals("无权操作该收货地址", error.getMessage());
        verify(addressMapper, never()).updateById(any(UserAddress.class));
    }

    @Test
    @DisplayName("删除是逻辑删除，且先校验归属")
    void deleteIsLogicalAndOwned() {
        when(addressMapper.selectOne(any())).thenReturn(address(9L, UserAddress.DEFAULT_NO));

        service.delete(9L);

        verify(addressMapper).deleteById(9L);
        ArgumentCaptor<Wrapper<UserAddress>> captor = wrapperCaptor();
        verify(addressMapper).selectOne(captor.capture());
        assertTrue(sqlOf(captor.getValue()).contains("user_id"));
    }

    @Test
    @DisplayName("设默认在同一事务里先清后设：两条 UPDATE 顺序不能反")
    void setDefaultClearsThenSets() {
        when(addressMapper.selectOne(any())).thenReturn(address(9L, UserAddress.DEFAULT_NO));
        when(addressMapper.update(any(), any())).thenReturn(1);

        service.setDefault(9L);

        InOrder order = inOrder(addressMapper);
        order.verify(addressMapper).update(any(), any());
        ArgumentCaptor<UserAddress> captor = ArgumentCaptor.forClass(UserAddress.class);
        order.verify(addressMapper).updateById(captor.capture());
        assertEquals(Long.valueOf(9L), captor.getValue().getId());
        assertEquals(Integer.valueOf(UserAddress.DEFAULT_YES), captor.getValue().getIsDefault());
    }

    @Test
    @DisplayName("清默认那条 UPDATE 带 user_id，不会把别人的默认地址一起清掉")
    void clearDefaultFiltersByUserId() {
        when(addressMapper.selectOne(any())).thenReturn(address(9L, UserAddress.DEFAULT_NO));
        when(addressMapper.update(any(), any())).thenReturn(1);

        service.setDefault(9L);

        ArgumentCaptor<Wrapper<UserAddress>> captor = wrapperCaptor();
        verify(addressMapper).update(any(), captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("user_id"), "缺少 user_id 条件：" + sql);
        assertTrue(((AbstractWrapper<UserAddress, ?, ?>) captor.getValue())
                .getParamNameValuePairs().containsValue(USER_ID));
    }

    @Test
    @DisplayName("未登录时 401，不触发任何查询")
    void rejectsAnonymousAccess() {
        UserContext.clear();

        BizException error = assertThrows(BizException.class, () -> service.list());

        assertEquals(401, error.getCode());
        verify(addressMapper, never()).selectList(any());
    }

    private UserAddress address(Long id, Integer isDefault) {
        UserAddress address = new UserAddress();
        address.setId(id);
        address.setUserId(USER_ID);
        address.setReceiverName("张三");
        address.setReceiverPhone("13800138000");
        address.setDetail("文三路 1 号");
        address.setIsDefault(isDefault);
        return address;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<UserAddress>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<UserAddress> wrapper) {
        return ((AbstractWrapper<UserAddress, ?, ?>) wrapper).getSqlSegment();
    }
}
