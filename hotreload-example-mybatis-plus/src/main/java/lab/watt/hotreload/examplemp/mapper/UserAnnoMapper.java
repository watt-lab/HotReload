package lab.watt.hotreload.examplemp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import lab.watt.hotreload.examplemp.entity.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

/**
 * 注解 SQL Mapper：验证 @Select 等注解 SQL 的热重载。
 */
@Mapper
public interface UserAnnoMapper extends BaseMapper<User> {

    @Select("select 'v1'")
    String annoTag();
}
