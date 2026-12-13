package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.entities.Node
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository

@Repository
interface NodeRepository : JpaRepository<Node, Long> {
    @Query("SELECT COUNT(n) FROM Node n WHERE n.hostId = :hostId")
    fun countForHost(
        @Param("hostId") hostId: Long
    ): Int

    @Query("SELECT COUNT(n) FROM Node n WHERE n.hostId = :hostId AND n.isDeleted = false")
    fun countActiveForHost(
        @Param("hostId") hostId: Long,
    ): Int

    @Query(
        """
        SELECT CASE WHEN COUNT(n) > 0 THEN true ELSE false END FROM Node n
        WHERE n.genesisByronFileId = :fileId
           OR n.genesisShelleyFileId = :fileId
           OR n.genesisAlonzoFileId = :fileId
           OR n.genesisConwayFileId = :fileId
           OR n.configFileId = :fileId
           OR n.genesisDijkstraFileId = :fileId
           OR n.topologyFileId = :fileId
           OR n.peerSnapshotFileId = :fileId
        """,
    )
    fun existsReferencingFileId(
        @Param("fileId") fileId: Long,
    ): Boolean

    @Query("SELECT n FROM Node n WHERE n.isDefault = true AND n.isDeleted = false")
    fun findDefault(): Node?

    @Query("SELECT n.poolId FROM Node n WHERE n.isDeleted=false AND n.poolId IS NOT NULL")
    fun findPoolIds(): List<String>

    @Query("SELECT n.name FROM Node n WHERE n.isDeleted=false AND lower(n.poolId) = lower(:poolId)")
    fun findByPoolId(
        @Param("poolId") poolId: String
    ): String?

    @Query("SELECT n FROM Node n WHERE n.isDeleted=false AND n.parentId = :parentId")
    fun findByParentId(
        @Param("parentId") parentId: Long
    ): List<Node>
}
