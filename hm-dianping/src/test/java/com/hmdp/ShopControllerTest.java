package com.hmdp;

import com.hmdp.controller.ShopController;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.service.IShopService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ShopControllerTest {
    @Test void detailPageCanReadShopThroughItsExistingUrl() throws Exception {
        IShopService service = mock(IShopService.class);
        Shop shop = new Shop();
        shop.setId(9001L);
        shop.setName("演示门店");
        when(service.QuerybyId(9001L)).thenReturn(Result.ok(shop));
        ShopController controller = new ShopController();
        controller.shopService = service;
        MockMvcBuilders.standaloneSetup(controller).build()
            .perform(get("/shop/9001"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.id").value(9001))
            .andExpect(jsonPath("$.data.name").value("演示门店"));
        verify(service).QuerybyId(9001L);
    }
}
