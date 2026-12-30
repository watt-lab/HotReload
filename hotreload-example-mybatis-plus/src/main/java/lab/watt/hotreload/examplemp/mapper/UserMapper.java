package lab.watt.hotreload.examplemp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import lab.watt.hotreload.examplemp.entity.User;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface UserMapper extends BaseMapper<User> {

    /**
     * 定义在 UserMapper.xml 中的自定义查询，用来验证 Mapper XML 热重载。
     */
    String findTag();
}